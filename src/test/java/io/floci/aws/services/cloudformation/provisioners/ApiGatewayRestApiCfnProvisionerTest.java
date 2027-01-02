package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigateway.model.ApiGatewayResource;
import io.floci.aws.services.apigateway.model.Authorizer;
import io.floci.aws.services.apigateway.model.Deployment;
import io.floci.aws.services.apigateway.model.EndpointConfiguration;
import io.floci.aws.services.apigateway.model.EndpointType;
import io.floci.aws.services.apigateway.model.Integration;
import io.floci.aws.services.apigateway.model.IntegrationResponse;
import io.floci.aws.services.apigateway.model.MethodConfig;
import io.floci.aws.services.apigateway.model.MethodResponse;
import io.floci.aws.services.apigateway.model.Model;
import io.floci.aws.services.apigateway.model.RequestValidator;
import io.floci.aws.services.apigateway.model.RestApi;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.s3.S3Service;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The REST API Gateway core types in isolation: the physical id and the exact Fn::GetAtt keys each
 * publishes, the inline-stage shortcut on a Deployment, what an update keeps or replaces, and what
 * each type deletes.
 */
class ApiGatewayRestApiCfnProvisionerTest {

    private final ApiGatewayService api = mock(ApiGatewayService.class);
    private final S3Service s3 = mock(S3Service.class);
    private final ApiGatewayRestApiCfnProvisioner provisioner =
            new ApiGatewayRestApiCfnProvisioner(api, s3, JacksonConfig.jsonMapper());
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Test
    void restApiPublishesIdAndRootResourceId() throws Exception {
        RestApi created = new RestApi();
        created.setId("api-1");
        when(api.createRestApi(eq("us-east-1"), anyMap())).thenReturn(created);
        when(api.findRootResourceId("us-east-1", "api-1")).thenReturn(Optional.of("root-1"));

        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");
        provisioner.provision(r, props("{\"Name\": \"shop\"}"), ctx());

        assertEquals("api-1", r.getPhysicalId());
        assertEquals(Set.of("RestApiId", "RootResourceId"), r.getAttributes().keySet());
        assertEquals("api-1", r.getAttributes().get("RestApiId"));
        assertEquals("root-1", r.getAttributes().get("RootResourceId"));
        verify(api, never()).putRestApi(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void restApiCreateDeletesTheApiItCreatedWhenItsBodyIsRejected() throws Exception {
        when(api.createRestApi(eq("us-east-1"), anyMap())).thenReturn(restApi("api-1", "shop", null, "REGIONAL"));
        when(api.findRootResourceId("us-east-1", "api-1")).thenReturn(Optional.of("root-1"));
        AwsException rejected = new AwsException("BadRequestException", "Invalid OpenAPI input", 400);
        when(api.putRestApi(eq("us-east-1"), eq("api-1"), eq("overwrite"), anyString())).thenThrow(rejected);
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"Name": "shop", "Body": {"openapi": "3.0.1", "paths": {}}}
                """), ctx()));

        assertSame(rejected, failure);
        verify(api).deleteRestApi("us-east-1", "api-1");
        // Already deleted, so the engine's create rollback has nothing left to delete.
        assertFalse(r.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    @Test
    void restApiCreateDeletesTheApiItCreatedWhenReapplyingItsNameFails() throws Exception {
        when(api.createRestApi(eq("us-east-1"), anyMap())).thenReturn(restApi("api-1", "shop", null, "REGIONAL"));
        when(api.findRootResourceId("us-east-1", "api-1")).thenReturn(Optional.of("root-1"));
        AwsException rejected = new AwsException("TooManyRequestsException", "Too Many Requests", 429);
        when(api.updateRestApi(eq("us-east-1"), eq("api-1"), any())).thenThrow(rejected);
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"Name": "shop", "Body": {"openapi": "3.0.1", "info": {"title": "other"}, "paths": {}}}
                """), ctx()));

        assertSame(rejected, failure);
        verify(api).putRestApi(eq("us-east-1"), eq("api-1"), eq("overwrite"), anyString());
        verify(api).deleteRestApi("us-east-1", "api-1");
    }

    @Test
    void restApiCreateLeavesTheApiToTheStackRollbackWhenItCannotDeleteIt() throws Exception {
        when(api.createRestApi(eq("us-east-1"), anyMap())).thenReturn(restApi("api-1", "shop", null, "REGIONAL"));
        when(api.findRootResourceId("us-east-1", "api-1")).thenReturn(Optional.of("root-1"));
        AwsException rejected = new AwsException("BadRequestException", "Invalid OpenAPI input", 400);
        when(api.putRestApi(eq("us-east-1"), eq("api-1"), eq("overwrite"), anyString())).thenThrow(rejected);
        AwsException cleanupFailure = new AwsException("TooManyRequestsException", "Too Many Requests", 429);
        doThrow(cleanupFailure).doNothing().when(api).deleteRestApi("us-east-1", "api-1");
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"Name": "shop", "Body": {"openapi": "3.0.1", "paths": {}}}
                """), ctx()));

        assertSame(rejected, failure);
        assertEquals(1, failure.getSuppressed().length);
        assertSame(cleanupFailure, failure.getSuppressed()[0]);
        // Marked as created by this stack, so the create rollback, or DeleteStack, deletes it again.
        assertEquals("api-1", r.getPhysicalId());
        assertEquals("true", r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
        assertFalse(r.getAttributes().containsKey(CfnRollback.REPLACEMENT_CLEANUP_ATTR));
        provisioner.delete(r, "us-east-1");
        verify(api, times(2)).deleteRestApi("us-east-1", "api-1");
    }

    @Test
    void restApiUpdateKeepsTheApiAndPatchesItInPlace() throws Exception {
        existingApi(restApi("api-1", "shop", "v1", "REGIONAL"));

        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");
        provisioner.provision(r, props("{\"Description\": \"v2\"}"), ctx("api-1"));

        assertEquals("api-1", r.getPhysicalId());
        assertEquals("root-1", r.getAttributes().get("RootResourceId"));
        verify(api, never()).createRestApi(anyString(), anyMap());
        // An undeclared Name keeps the API's own rather than a newly generated one, and an
        // undeclared EndpointConfiguration is left alone.
        verify(api).updateRestApi("us-east-1", "api-1", List.of(
                op("replace", "/name", "shop"), op("replace", "/description", "v2")));
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void restApiUpdateAppliesAChangedEndpointConfiguration() throws Exception {
        existingApi(restApi("api-1", "shop", null, "REGIONAL"));

        provisioner.provision(resource("AWS::ApiGateway::RestApi", "Api"), props("""
                {"Name": "shop", "EndpointConfiguration": {"Types": ["PRIVATE"], "VpcEndpointIds": ["vpce-1"]}}
                """), ctx("api-1"));

        // The type's path names the type the API has now.
        verify(api).updateRestApi("us-east-1", "api-1", List.of(
                op("replace", "/name", "shop"), op("replace", "/description", null),
                op("replace", "/endpointConfiguration/types/REGIONAL", "PRIVATE"),
                op("add", "/endpointConfiguration/vpcEndpointIds", "vpce-1")));
    }

    @Test
    void restApiUpdateRejectsMoreThanOneEndpointTypeBeforeChangingAnything() throws Exception {
        existingApi(restApi("api-1", "shop", "v1", "REGIONAL"));
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");

        // CreateRestApi rejects the same list.
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"Name": "shop", "Description": "v2", "EndpointConfiguration": {"Types": ["REGIONAL", "EDGE"]}}
                """), ctx("api-1")));

        assertEquals("BadRequestException", e.getErrorCode());
        verify(api, never()).updateRestApi(anyString(), anyString(), any());
        assertFalse(r.getAttributes().containsKey(CfnRollback.REST_API_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void restApiRollbackPutsBackWhatTheUpdatePatched() throws Exception {
        existingApi(restApi("api-1", "shop", "v1", "REGIONAL"));
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");
        provisioner.provision(r, props("""
                {"Name": "shop", "Description": "v2",
                 "EndpointConfiguration": {"Types": ["PRIVATE"], "VpcEndpointIds": ["vpce-1"]}}
                """), ctx("api-1"));
        when(api.getRestApi("us-east-1", "api-1")).thenReturn(restApi("api-1", "shop", "v2", "PRIVATE", "vpce-1"));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(api).updateRestApi("us-east-1", "api-1", List.of(
                op("replace", "/name", "shop"), op("replace", "/description", "v1"),
                op("replace", "/endpointConfiguration/types/PRIVATE", "REGIONAL"),
                op("remove", "/endpointConfiguration/vpcEndpointIds", "vpce-1")));
        assertFalse(r.getAttributes().containsKey(CfnRollback.REST_API_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void restApiUpdatePatchesOnlyTheSettingsThatChange() throws Exception {
        existingApi(restApiWithSettings(List.of("image/png", "image/gif"), "AUTHORIZER", 1024));

        provisioner.provision(resource("AWS::ApiGateway::RestApi", "Api"), props("""
                {"Name": "shop", "BinaryMediaTypes": ["image/png", "application/x~y"],
                 "ApiKeySourceType": "AUTHORIZER", "MinimumCompressionSize": 0}
                """), ctx("api-1"));

        verify(api).updateRestApi("us-east-1", "api-1", List.of(
                op("replace", "/name", "shop"), op("replace", "/description", null),
                Map.of("op", "remove", "path", "/binaryMediaTypes/image~1gif"),
                Map.of("op", "add", "path", "/binaryMediaTypes/application~1x~0y"),
                op("replace", "/minimumCompressionSize", "0")));
    }

    @Test
    void restApiUpdatePutsBackTheDefaultOnlyOfASettingTheTemplateDrops() throws Exception {
        existingApi(restApiWithSettings(List.of("image/png"), "AUTHORIZER", 1024));

        provisioner.provision(resource("AWS::ApiGateway::RestApi", "Api"), props("{\"Name\": \"shop\"}"),
                ctx("api-1", props("{\"Name\": \"shop\", \"ApiKeySourceType\": \"AUTHORIZER\"}")));

        verify(api).updateRestApi("us-east-1", "api-1", List.of(
                op("replace", "/name", "shop"), op("replace", "/description", null),
                op("replace", "/apiKeySource", "HEADER")));
    }

    @Test
    void restApiRollbackOfAnUpdateThatAppliedABodyIsNotImplemented() throws Exception {
        existingApi(restApi("api-1", "shop", "v1", "REGIONAL"));
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");
        provisioner.provision(r, props("""
                {"Name": "shop", "Body": {"openapi": "3.0.1", "info": {"title": "shop"}, "paths": {}}}
                """), ctx("api-1"));
        verify(api).putRestApi(eq("us-east-1"), eq("api-1"), eq("overwrite"), anyString());

        // PutRestApi replaced the API's resources, methods and models, which the snapshot does not hold.
        assertFalse(provisioner.rollbackUpdate(r));
    }

    @Test
    void restApiUpdateWhoseBodyIsRejectedPutsThePatchBack() throws Exception {
        existingApi(restApi("api-1", "shop", "v1", "REGIONAL"));
        when(api.putRestApi(eq("us-east-1"), eq("api-1"), eq("overwrite"), anyString()))
                .thenThrow(new AwsException("BadRequestException", "Invalid OpenAPI input", 400));
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"Name": "shop", "Description": "v2", "Body": {"openapi": "3.0.1", "paths": {}}}
                """), ctx("api-1")));

        verify(api).updateRestApi("us-east-1", "api-1", List.of(
                op("replace", "/name", "shop"), op("replace", "/description", "v2")));
        verify(api).updateRestApi("us-east-1", "api-1", List.of(
                op("replace", "/name", "shop"), op("replace", "/description", "v1")));
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        // The stack still holds the API it kept.
        verify(api, never()).deleteRestApi(anyString(), anyString());
    }

    @Test
    void restApiUpdateReportsARollbackFailureWhenItsPatchCannotBePutBack() throws Exception {
        RestApi existing = restApi("api-1", "shop", "v1", "REGIONAL");
        existingApi(existing);
        when(api.putRestApi(eq("us-east-1"), eq("api-1"), eq("overwrite"), anyString()))
                .thenThrow(new AwsException("BadRequestException", "Invalid OpenAPI input", 400));
        AwsException restoreFailure = new AwsException("TooManyRequestsException", "Too Many Requests", 429);
        when(api.updateRestApi(eq("us-east-1"), eq("api-1"), any())).thenReturn(existing).thenThrow(restoreFailure);
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"Name": "shop", "Description": "v2", "Body": {"openapi": "3.0.1", "paths": {}}}
                """), ctx("api-1")));

        assertEquals("BadRequestException", failure.getErrorCode());
        assertSame(restoreFailure, failure.getSuppressed()[0]);
        assertTrue(r.getAttributes().getOrDefault(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, "").contains("api-1"));
        verify(api, never()).deleteRestApi(anyString(), anyString());
    }

    @Test
    void restApiUpdateReportsARollbackFailureOnceItsDocumentWasApplied() throws Exception {
        StackResource r = updateWhoseReapplyFailsAfterItsDocumentWasApplied();

        // The patch and the policy are put back, but the definition the document replaced cannot
        // be, which is reported rather than claimed restored.
        verify(api).updateRestApi("us-east-1", "api-1", List.of(
                op("replace", "/name", "shop"), op("replace", "/description", "v1"),
                op("replace", "/policy", "")));
        assertTrue(r.getAttributes().getOrDefault(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, "")
                .contains("OpenAPI document was already applied"));
        verify(api, never()).deleteRestApi(anyString(), anyString());
    }

    @Test
    void restApiRetriedRollbackFailsAgainOnceTheDocumentWasApplied() throws Exception {
        StackResource attempted = updateWhoseReapplyFailsAfterItsDocumentWasApplied();
        StackResource previous = committedRestApi("api-1");

        provisioner.mergeFailedUpdateResourceTracking(previous, attempted);

        // ContinueUpdateRollback asks again, and is told again that this rollback cannot be done.
        assertTrue(previous.getAttributes().containsKey(CfnRollback.REST_API_UPDATE_SNAPSHOT_ATTR));
        assertFalse(provisioner.rollbackUpdate(previous));
        assertFalse(provisioner.rollbackUpdate(previous));
    }

    @Test
    void restApiRetriedRollbackPutsBackThePatchWhoseFirstRestoreFailed() throws Exception {
        RestApi existing = restApi("api-1", "shop", "v1", "REGIONAL");
        existingApi(existing);
        when(api.putRestApi(eq("us-east-1"), eq("api-1"), eq("overwrite"), anyString()))
                .thenThrow(new AwsException("BadRequestException", "Invalid OpenAPI input", 400));
        when(api.updateRestApi(eq("us-east-1"), eq("api-1"), any())).thenReturn(existing)
                .thenThrow(new AwsException("TooManyRequestsException", "Too Many Requests", 429))
                .thenReturn(existing);
        StackResource attempted = resource("AWS::ApiGateway::RestApi", "Api");
        assertThrows(AwsException.class, () -> provisioner.provision(attempted, props("""
                {"Name": "shop", "Description": "v2", "Body": {"openapi": "3.0.1", "paths": {}}}
                """), ctx("api-1")));
        StackResource previous = committedRestApi("api-1");

        provisioner.mergeFailedUpdateResourceTracking(previous, attempted);

        assertTrue(provisioner.rollbackUpdate(previous));
        verify(api, times(2)).updateRestApi("us-east-1", "api-1", List.of(
                op("replace", "/name", "shop"), op("replace", "/description", "v1")));
        assertFalse(previous.getAttributes().containsKey(CfnRollback.REST_API_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void restApiFailedUpdateWhoseOwnUndoCompletedLeavesNoSnapshotForARetry() throws Exception {
        existingApi(restApi("api-1", "shop", "v1", "REGIONAL"));
        when(api.putRestApi(eq("us-east-1"), eq("api-1"), eq("overwrite"), anyString()))
                .thenThrow(new AwsException("BadRequestException", "Invalid OpenAPI input", 400));
        StackResource attempted = resource("AWS::ApiGateway::RestApi", "Api");
        assertThrows(AwsException.class, () -> provisioner.provision(attempted, props("""
                {"Name": "shop", "Description": "v2", "Body": {"openapi": "3.0.1", "paths": {}}}
                """), ctx("api-1")));
        StackResource previous = committedRestApi("api-1");

        provisioner.mergeFailedUpdateResourceTracking(previous, attempted);

        // The patch was already put back, so the restored resource owes no rollback.
        assertFalse(previous.getAttributes().containsKey(CfnRollback.REST_API_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void restApiUpdatePutsThePatchBackWhenTheRootResourceIsMissing() throws Exception {
        existingApi(restApi("api-1", "shop", "v1", "REGIONAL"));
        when(api.findRootResourceId("us-east-1", "api-1")).thenReturn(Optional.empty());
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");

        assertThrows(RuntimeException.class, () -> provisioner.provision(r, props("""
                {"Name": "shop", "Description": "v2"}
                """), ctx("api-1")));

        verify(api).updateRestApi("us-east-1", "api-1", List.of(
                op("replace", "/name", "shop"), op("replace", "/description", "v1")));
        verify(api, never()).deleteRestApi(anyString(), anyString());
    }

    @Test
    void restApiUpdateRecreatesAnApiRemovedOutOfBandAndItsRollbackDeletesIt() throws Exception {
        when(api.getRestApi("us-east-1", "api-1"))
                .thenThrow(new AwsException("NotFoundException", "Invalid API id specified", 404));
        when(api.createRestApi(eq("us-east-1"), anyMap())).thenReturn(restApi("api-2", "shop", null, "REGIONAL"));
        when(api.findRootResourceId("us-east-1", "api-2")).thenReturn(Optional.of("root-2"));
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");

        provisioner.provision(r, props("{\"Name\": \"shop\"}"), ctx("api-1"));
        assertEquals("api-2", r.getPhysicalId());
        assertEquals("root-2", r.getAttributes().get("RootResourceId"));

        assertTrue(provisioner.rollbackUpdate(r));
        assertEquals("api-1", r.getPhysicalId());
        verify(api).deleteRestApi("us-east-1", "api-2");
    }

    @Test
    void restApiUpdateDeletesTheRecreatedApiWhenItsBodyIsRejected() throws Exception {
        when(api.getRestApi("us-east-1", "api-1"))
                .thenThrow(new AwsException("NotFoundException", "Invalid API id specified", 404));
        when(api.createRestApi(eq("us-east-1"), anyMap())).thenReturn(restApi("api-2", "shop", null, "REGIONAL"));
        when(api.findRootResourceId("us-east-1", "api-2")).thenReturn(Optional.of("root-2"));
        when(api.putRestApi(eq("us-east-1"), eq("api-2"), eq("overwrite"), anyString()))
                .thenThrow(new AwsException("BadRequestException", "Invalid OpenAPI input", 400));
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"Name": "shop", "Body": {"openapi": "3.0.1", "paths": {}}}
                """), ctx("api-1")));

        // The failed update leaves the stack with its previous resource, so nothing else would delete it.
        verify(api).deleteRestApi("us-east-1", "api-2");
    }

    @Test
    void restApiUpdateDeletesTheRecreatedApiWhenReapplyingItsNameFails() throws Exception {
        when(api.getRestApi("us-east-1", "api-1"))
                .thenThrow(new AwsException("NotFoundException", "Invalid API id specified", 404));
        when(api.createRestApi(eq("us-east-1"), anyMap())).thenReturn(restApi("api-2", "shop", null, "REGIONAL"));
        when(api.findRootResourceId("us-east-1", "api-2")).thenReturn(Optional.of("root-2"));
        AwsException reapplyFailure = new AwsException("TooManyRequestsException", "Too Many Requests", 429);
        when(api.updateRestApi(eq("us-east-1"), eq("api-2"), any())).thenThrow(reapplyFailure);
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"Name": "shop", "Body": {"openapi": "3.0.1", "paths": {}}}
                """), ctx("api-1")));

        assertSame(reapplyFailure, failure);
        verify(api).deleteRestApi("us-east-1", "api-2");
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void restApiUpdateListsARecreatedApiItCannotDeleteAndReportsTheRollbackFailure() throws Exception {
        when(api.getRestApi("us-east-1", "api-1"))
                .thenThrow(new AwsException("NotFoundException", "Invalid API id specified", 404));
        when(api.createRestApi(eq("us-east-1"), anyMap())).thenReturn(restApi("api-2", "shop", null, "REGIONAL"));
        when(api.findRootResourceId("us-east-1", "api-2")).thenReturn(Optional.of("root-2"));
        when(api.putRestApi(eq("us-east-1"), eq("api-2"), eq("overwrite"), anyString()))
                .thenThrow(new AwsException("BadRequestException", "Invalid OpenAPI input", 400));
        doThrow(new AwsException("TooManyRequestsException", "Too Many Requests", 429))
                .when(api).deleteRestApi("us-east-1", "api-2");
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"Name": "shop", "Body": {"openapi": "3.0.1", "paths": {}}}
                """), ctx("api-1")));

        assertEquals("BadRequestException", failure.getErrorCode());
        assertEquals(1, failure.getSuppressed().length);
        assertTrue(r.getAttributes().getOrDefault(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, "").contains("api-2"));
        // Listed for the next cleanup, which the resource the engine restores inherits.
        assertTrue(r.getAttributes().getOrDefault(CfnRollback.REPLACEMENT_CLEANUP_ATTR, "").contains("\"api-2\""));
    }

    @Test
    void resourcePublishesResourceId() throws Exception {
        ApiGatewayResource res = new ApiGatewayResource();
        res.setId("res-1");
        when(api.createResource(eq("us-east-1"), eq("api-1"), eq("root-1"), anyMap())).thenReturn(res);

        StackResource r = resource("AWS::ApiGateway::Resource", "Res");
        provisioner.provision(r, props("""
                {"RestApiId": "api-1", "ParentId": "root-1", "PathPart": "orders"}
                """), ctx());

        assertEquals("res-1", r.getPhysicalId());
        assertEquals("res-1", r.getAttributes().get("ResourceId"));
    }

    @Test
    void resourceUpdateKeepsAnUnchangedResource() throws Exception {
        when(api.getResource("us-east-1", "api-1", "res-1")).thenReturn(apiResource("res-1", "root-1", "orders"));

        StackResource r = resource("AWS::ApiGateway::Resource", "Res");
        provisioner.provision(r, props("""
                {"RestApiId": "api-1", "ParentId": "root-1", "PathPart": "orders"}
                """), ctx("res-1"));

        assertEquals("res-1", r.getPhysicalId());
        assertEquals("res-1", r.getAttributes().get("ResourceId"));
        verify(api, never()).createResource(anyString(), anyString(), anyString(), anyMap());
        verify(api, never()).deleteResource(anyString(), anyString(), anyString());
    }

    @Test
    void resourceReplacementDeletesTheDisplacedResourceOnlyOnceTheUpdateCommits() throws Exception {
        StackResource r = replacedResource();

        assertEquals("res-2", r.getPhysicalId());
        verify(api, never()).deleteResource(anyString(), anyString(), anyString());
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals("res-1", provisioner.updateCleanupPhysicalId(r));

        assertTrue(provisioner.completeUpdate(r).complete());
        verify(api).deleteResource("us-east-1", "api-1", "res-1");
    }

    @Test
    void resourceReplacementRollsBackToTheDisplacedResource() throws Exception {
        StackResource r = replacedResource();

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals("res-1", r.getPhysicalId());
        assertEquals("res-1", r.getAttributes().get("ResourceId"));
        verify(api).deleteResource("us-east-1", "api-1", "res-2");
        verify(api, never()).deleteResource("us-east-1", "api-1", "res-1");
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void rollbackOfAKeptResourceHasNothingToUndo() throws Exception {
        when(api.getResource("us-east-1", "api-1", "res-1")).thenReturn(apiResource("res-1", "root-1", "orders"));
        StackResource r = resource("AWS::ApiGateway::Resource", "Res");
        provisioner.provision(r, props("""
                {"RestApiId": "api-1", "ParentId": "root-1", "PathPart": "orders"}
                """), ctx("res-1"));

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals("res-1", r.getPhysicalId());
        verify(api, never()).createResource(anyString(), anyString(), anyString(), anyMap());
        verify(api, never()).deleteResource(anyString(), anyString(), anyString());
    }

    @Test
    void rollbackOfAKeptMethodRestoresItsCompletePriorConfiguration() throws Exception {
        MethodConfig prior = priorMethod();
        when(api.getMethod("us-east-1", "a1b2c3", "d4e5f6", "GET")).thenReturn(prior);
        StackResource r = resource("AWS::ApiGateway::Method", "Get");
        provisioner.provision(r, props("""
                {"RestApiId": "a1b2c3", "ResourceId": "d4e5f6", "HttpMethod": "GET"}
                """), ctx("a1b2c3-d4e5f6-GET"));

        prior.getMethodIntegration().setCredentials("role-b");
        assertTrue(provisioner.rollbackUpdate(r));
        ArgumentCaptor<MethodConfig> restored = ArgumentCaptor.forClass(MethodConfig.class);
        verify(api).restoreMethod(eq("us-east-1"), eq("a1b2c3"), eq("d4e5f6"), eq("GET"),
                restored.capture());
        assertEquals("role-a", restored.getValue().getMethodIntegration().getCredentials());
        assertEquals(Map.of("application/json", "OldModel"), restored.getValue().getRequestModels());
        assertEquals(Map.of("method.response.header.X-Old", true),
                restored.getValue().getMethodResponses().get("200").responseParameters());
        assertEquals("old-body", restored.getValue().getMethodIntegration()
                .getIntegrationResponses().get("200").responseTemplates().get("application/json"));
        assertFalse(r.getAttributes().containsKey(CfnRollback.APIGW_METHOD_UPDATE_SNAPSHOT_ATTR));
        verify(api, never()).deleteMethod(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void rollbackRemovesAMethodRecreatedAfterThePreviousOneWentMissing() throws Exception {
        when(api.getMethod("us-east-1", "a1b2c3", "d4e5f6", "GET"))
                .thenThrow(new AwsException("NotFoundException", "Invalid method specified", 404));
        StackResource r = resource("AWS::ApiGateway::Method", "Get");

        provisioner.provision(r, props("""
                {"RestApiId": "a1b2c3", "ResourceId": "d4e5f6", "HttpMethod": "GET"}
                """), ctx("a1b2c3-d4e5f6-GET"));

        assertTrue(provisioner.rollbackUpdate(r));
        verify(api).deleteMethod("us-east-1", "a1b2c3", "d4e5f6", "GET");
        verify(api, never()).restoreMethod(anyString(), anyString(), anyString(), anyString(), any());
        assertFalse(r.getAttributes().containsKey(CfnRollback.APIGW_METHOD_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void rollbackOfAMethodWhoseResourceIsGoneHasNothingToRemove() throws Exception {
        when(api.getMethod("us-east-1", "a1b2c3", "d4e5f6", "GET"))
                .thenThrow(new AwsException("NotFoundException", "Invalid Resource identifier specified", 404));
        StackResource r = resource("AWS::ApiGateway::Method", "Get");
        provisioner.provision(r, props("""
                {"RestApiId": "a1b2c3", "ResourceId": "d4e5f6", "HttpMethod": "GET"}
                """), ctx("a1b2c3-d4e5f6-GET"));
        doThrow(new AwsException("NotFoundException", "Invalid Resource identifier specified", 404))
                .when(api).deleteMethod("us-east-1", "a1b2c3", "d4e5f6", "GET");

        assertTrue(provisioner.rollbackUpdate(r));
        assertFalse(r.getAttributes().containsKey(CfnRollback.APIGW_METHOD_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void failedMethodIntegrationUpdateRestoresThePriorMethodImmediately() throws Exception {
        when(api.getMethod("us-east-1", "a1b2c3", "d4e5f6", "GET")).thenReturn(priorMethod());
        AwsException rejected = new AwsException("BadRequestException", "integration rejected", 400);
        when(api.putIntegration(eq("us-east-1"), eq("a1b2c3"), eq("d4e5f6"), eq("GET"), anyMap()))
                .thenThrow(rejected);
        StackResource r = resource("AWS::ApiGateway::Method", "Get");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"RestApiId": "a1b2c3", "ResourceId": "d4e5f6", "HttpMethod": "GET",
                 "Integration": {"Type": "AWS", "Credentials": "role-b"}}
                """), ctx("a1b2c3-d4e5f6-GET")));

        assertSame(rejected, failure);
        verify(api).restoreMethod(eq("us-east-1"), eq("a1b2c3"), eq("d4e5f6"), eq("GET"), any());
        assertFalse(r.getAttributes().containsKey(CfnRollback.APIGW_METHOD_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void failedMethodRestoreCarriesItsSnapshotForRollbackRetry() throws Exception {
        when(api.getMethod("us-east-1", "a1b2c3", "d4e5f6", "GET")).thenReturn(priorMethod());
        AwsException rejected = new AwsException("BadRequestException", "integration rejected", 400);
        when(api.putIntegration(eq("us-east-1"), eq("a1b2c3"), eq("d4e5f6"), eq("GET"), anyMap()))
                .thenThrow(rejected);
        AwsException restoreFailure = new AwsException("InternalFailure", "restore failed", 500);
        doThrow(restoreFailure).doNothing().when(api).restoreMethod(eq("us-east-1"), eq("a1b2c3"),
                eq("d4e5f6"), eq("GET"), any());
        StackResource attempted = resource("AWS::ApiGateway::Method", "Get");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(attempted, props("""
                {"RestApiId": "a1b2c3", "ResourceId": "d4e5f6", "HttpMethod": "GET",
                 "Integration": {"Type": "AWS", "Credentials": "role-b"}}
                """), ctx("a1b2c3-d4e5f6-GET")));

        assertSame(rejected, failure);
        assertSame(restoreFailure, failure.getSuppressed()[0]);
        StackResource previous = resource("AWS::ApiGateway::Method", "Get");
        provisioner.mergeFailedUpdateResourceTracking(previous, attempted);
        assertTrue(previous.getAttributes().containsKey(CfnRollback.APIGW_METHOD_UPDATE_SNAPSHOT_ATTR));
        assertTrue(provisioner.rollbackUpdate(previous));
        assertFalse(previous.getAttributes().containsKey(CfnRollback.APIGW_METHOD_UPDATE_SNAPSHOT_ATTR));
        verify(api, times(2)).restoreMethod(eq("us-east-1"), eq("a1b2c3"), eq("d4e5f6"), eq("GET"), any());
    }

    @Test
    void resourceReplacementKeepsTheDisplacedResourceUnderRetain() throws Exception {
        StackResource r = replacedResource();
        r.setUpdateReplacePolicy("Retain");

        provisioner.completeUpdate(r);

        verify(api, never()).deleteResource(anyString(), anyString(), anyString());
    }

    @Test
    void resourceDeleteRemovesItFromTheApiItWasCreatedOn() throws Exception {
        when(api.createResource(eq("us-east-1"), eq("api-1"), eq("root-1"), anyMap()))
                .thenReturn(apiResource("res-1", "root-1", "orders"));
        StackResource r = resource("AWS::ApiGateway::Resource", "Res");
        provisioner.provision(r, props("""
                {"RestApiId": "api-1", "ParentId": "root-1", "PathPart": "orders"}
                """), ctx());

        provisioner.delete(r, "us-east-1");

        verify(api).deleteResource("us-east-1", "api-1", "res-1");
    }

    @Test
    void authorizerPublishesAuthorizerId() throws Exception {
        Authorizer authorizer = new Authorizer();
        authorizer.setId("auth-1");
        when(api.createAuthorizer(eq("us-east-1"), eq("api-1"), anyMap())).thenReturn(authorizer);

        StackResource r = resource("AWS::ApiGateway::Authorizer", "Auth");
        provisioner.provision(r, props("""
                {"RestApiId": "api-1", "Name": "jwt", "Type": "TOKEN"}
                """), ctx());

        assertEquals("auth-1", r.getPhysicalId());
        assertEquals("auth-1", r.getAttributes().get("AuthorizerId"));
    }

    /**
     * A COGNITO_USER_POOLS authorizer with no provider ARNs rejects every token, so dropping the
     * property turns a correct template into a 401 on every request.
     */
    @Test
    void authorizerForwardsProviderArns() throws Exception {
        Authorizer authorizer = new Authorizer();
        authorizer.setId("auth-1");
        when(api.createAuthorizer(eq("us-east-1"), eq("api-1"), anyMap())).thenReturn(authorizer);

        StackResource r = resource("AWS::ApiGateway::Authorizer", "Auth");
        provisioner.provision(r, props("""
                {"RestApiId": "api-1", "Name": "cognito", "Type": "COGNITO_USER_POOLS",
                 "IdentitySource": "method.request.header.Authorization",
                 "ProviderARNs": ["arn:aws:cognito-idp:us-east-1:000000000000:userpool/us-east-1_abc"]}
                """), ctx());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.forClass(Map.class);
        verify(api).createAuthorizer(eq("us-east-1"), eq("api-1"), request.capture());
        assertEquals(List.of("arn:aws:cognito-idp:us-east-1:000000000000:userpool/us-east-1_abc"),
                request.getValue().get("providerARNs"));
    }

    @Test
    void methodUsesTheCompositePhysicalIdAndProvisionsItsIntegration() throws Exception {
        StackResource r = resource("AWS::ApiGateway::Method", "Get");
        provisioner.provision(r, props("""
                {"RestApiId": "api-1", "ResourceId": "res-1", "HttpMethod": "GET",
                 "Integration": {"Type": "AWS_PROXY", "IntegrationHttpMethod": "POST", "Uri": "arn:..."}}
                """), ctx());

        assertEquals("api-1-res-1-GET", r.getPhysicalId());
        verify(api).putMethodReplacing(eq("us-east-1"), eq("api-1"), eq("res-1"), eq("GET"), anyMap());
        verify(api).putIntegration(eq("us-east-1"), eq("api-1"), eq("res-1"), eq("GET"), anyMap());
    }

    @Test
    void methodReplacementDeletesTheDisplacedMethodAtItsRecordedLocation() throws Exception {
        // Neither the API id nor the HTTP method can be told apart from the joining hyphens of
        // "my-api-d4e5f6-X-OLD", so only the recorded location names the method to delete.
        StackResource r = resource("AWS::ApiGateway::Method", "Custom");
        provisioner.provision(r, props("""
                {"RestApiId": "my-api", "ResourceId": "d4e5f6", "HttpMethod": "X-OLD"}
                """), ctx());
        provisioner.provision(r, props("""
                {"RestApiId": "my-api", "ResourceId": "d4e5f6", "HttpMethod": "POST"}
                """), ctx("my-api-d4e5f6-X-OLD"));

        assertEquals("my-api-d4e5f6-POST", r.getPhysicalId());
        verify(api, never()).deleteMethod(anyString(), anyString(), anyString(), anyString());

        provisioner.completeUpdate(r);
        verify(api).deleteMethod("us-east-1", "my-api", "d4e5f6", "X-OLD");
    }

    @Test
    void methodUpdateOfTheSameMethodDeletesNothing() throws Exception {
        when(api.getMethod("us-east-1", "a1b2c3", "d4e5f6", "GET")).thenReturn(priorMethod());
        StackResource r = resource("AWS::ApiGateway::Method", "Get");
        provisioner.provision(r, props("""
                {"RestApiId": "a1b2c3", "ResourceId": "d4e5f6", "HttpMethod": "GET"}
                """), ctx("a1b2c3-d4e5f6-get"));

        assertEquals("a1b2c3-d4e5f6-get", r.getPhysicalId());
        verify(api).putMethodReplacing(eq("us-east-1"), eq("a1b2c3"), eq("d4e5f6"), eq("GET"), anyMap());
        assertFalse(provisioner.hasReplacementUpdate(r));
        assertTrue(r.getAttributes().containsKey(CfnRollback.APIGW_METHOD_UPDATE_SNAPSHOT_ATTR));
        provisioner.completeUpdate(r);
        assertFalse(r.getAttributes().containsKey(CfnRollback.APIGW_METHOD_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void methodDeleteUsesTheRecordedLocationOfAHyphenatedMethod() throws Exception {
        StackResource r = resource("AWS::ApiGateway::Method", "Custom");
        provisioner.provision(r, props("""
                {"RestApiId": "my-api", "ResourceId": "d4e5f6", "HttpMethod": "X-CUSTOM"}
                """), ctx());

        provisioner.delete(r, "us-east-1");

        verify(api).deleteMethod("us-east-1", "my-api", "d4e5f6", "X-CUSTOM");
    }

    @Test
    void methodPassesItsRequestValidatorAndRequestModels() throws Exception {
        StackResource r = resource("AWS::ApiGateway::Method", "Put");
        provisioner.provision(r, props("""
                {"RestApiId": "api-1", "ResourceId": "res-1", "HttpMethod": "PUT",
                 "RequestValidatorId": "val-1", "RequestModels": {"application/json": "Item"}}
                """), ctx());

        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.forClass(Map.class);
        verify(api).putMethodReplacing(eq("us-east-1"), eq("api-1"), eq("res-1"), eq("PUT"), request.capture());
        assertEquals("val-1", request.getValue().get("requestValidatorId"));
        assertEquals(Map.of("application/json", "Item"), request.getValue().get("requestModels"));
    }

    @Test
    void methodDeclaresItsRequestParameters() throws Exception {
        StackResource r = resource("AWS::ApiGateway::Method", "Get");
        provisioner.provision(r, props("""
                {"RestApiId": "api-1", "ResourceId": "res-1", "HttpMethod": "GET",
                 "RequestParameters": {"method.request.path.id": true, "method.request.querystring.q": "false"}}
                """), ctx());

        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.forClass(Map.class);
        verify(api).putMethodReplacing(eq("us-east-1"), eq("api-1"), eq("res-1"), eq("GET"), request.capture());
        assertEquals(Map.of("method.request.path.id", true, "method.request.querystring.q", false),
                request.getValue().get("requestParameters"));
    }

    @Test
    void methodPassesItsOperationName() throws Exception {
        StackResource r = resource("AWS::ApiGateway::Method", "Get");
        provisioner.provision(r, props("""
                {"RestApiId": "api-1", "ResourceId": "res-1", "HttpMethod": "GET", "OperationName": "listPets"}
                """), ctx());

        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.forClass(Map.class);
        verify(api).putMethodReplacing(eq("us-east-1"), eq("api-1"), eq("res-1"), eq("GET"), request.capture());
        assertEquals("listPets", request.getValue().get("operationName"));
    }

    @Test
    void modelPublishesItsNameAndIsDeletedByName() throws Exception {
        StackResource r = resource("AWS::ApiGateway::Model", "Item");
        provisioner.provision(r, props("""
                {"RestApiId": "api-1", "Name": "Item", "ContentType": "application/json",
                 "Description": "an item", "Schema": {"type": "object"}}
                """), ctx());

        assertEquals("Item", r.getPhysicalId());
        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.forClass(Map.class);
        verify(api).createModel(eq("us-east-1"), eq("api-1"), request.capture());
        assertEquals("Item", request.getValue().get("name"));
        assertEquals("application/json", request.getValue().get("contentType"));
        assertEquals("{\"type\":\"object\"}", request.getValue().get("schema"));

        provisioner.delete(r, "us-east-1");

        verify(api).deleteModel("us-east-1", "api-1", "Item");
    }

    @Test
    void modelWithoutANameGetsAnAlphanumericOne() throws Exception {
        StackResource r = resource("AWS::ApiGateway::Model", "Item");
        provisioner.provision(r, props("{\"RestApiId\": \"api-1\"}"), ctx());

        assertTrue(r.getPhysicalId().matches("[A-Za-z0-9]+Item[0-9a-f]{12}"), r.getPhysicalId());
        verify(api).createModel(eq("us-east-1"), eq("api-1"), anyMap());
    }

    @Test
    void modelWithANameThatIsNotAlphanumericIsRefused() throws Exception {
        StackResource r = resource("AWS::ApiGateway::Model", "Item");

        assertThrows(AwsException.class, () -> provisioner.provision(r,
                props("{\"RestApiId\": \"api-1\", \"Name\": \"bad-name\"}"), ctx()));

        verify(api, never()).createModel(anyString(), anyString(), anyMap());
    }

    @Test
    void modelUpdateKeepsTheModelAndPatchesItsDescriptionAndSchema() throws Exception {
        when(api.getModel("us-east-1", "api-1", "Item")).thenReturn(new Model());
        StackResource r = resource("AWS::ApiGateway::Model", "Item");

        provisioner.provision(r, props("""
                {"RestApiId": "api-1", "Name": "Item", "ContentType": "application/json",
                 "Description": "new", "Schema": {"type": "string"}}
                """), ctx("Item", props("""
                {"RestApiId": "api-1", "Name": "Item", "ContentType": "application/json",
                 "Description": "old", "Schema": {"type": "object"}}
                """)));

        assertEquals("Item", r.getPhysicalId());
        ArgumentCaptor<List<Map<String, String>>> ops = ArgumentCaptor.forClass(List.class);
        verify(api).updateModel(eq("us-east-1"), eq("api-1"), eq("Item"), ops.capture());
        assertEquals(List.of(
                Map.of("op", "replace", "path", "/description", "value", "new"),
                Map.of("op", "replace", "path", "/schema", "value", "{\"type\":\"string\"}")), ops.getValue());
        verify(api, never()).createModel(anyString(), anyString(), anyMap());
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void modelReplacementUnderItsOwnNameIsRefused() throws Exception {
        StackResource r = resource("AWS::ApiGateway::Model", "Item");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"RestApiId": "api-1", "Name": "Item", "ContentType": "text/xml"}
                """), ctx("Item", props("""
                {"RestApiId": "api-1", "Name": "Item", "ContentType": "application/json"}
                """))));

        verify(api, never()).createModel(anyString(), anyString(), anyMap());
    }

    @Test
    void modelMovedToAnotherApiIsCreatedThereAndTheOldOneDeletedOnCommit() throws Exception {
        StackResource r = resource("AWS::ApiGateway::Model", "Item");
        provisioner.provision(r, props("{\"RestApiId\": \"api-1\", \"Name\": \"First\"}"), ctx());

        provisioner.provision(r, props("{\"RestApiId\": \"api-2\", \"Name\": \"Second\"}"),
                ctx("First", props("{\"RestApiId\": \"api-1\", \"Name\": \"First\"}")));

        assertEquals("Second", r.getPhysicalId());
        verify(api).createModel(eq("us-east-1"), eq("api-2"), anyMap());
        assertTrue(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void requestValidatorPublishesItsIdAndIsDeletedById() throws Exception {
        RequestValidator created = new RequestValidator();
        created.setId("val-1");
        when(api.createRequestValidator(eq("us-east-1"), eq("api-1"), anyMap())).thenReturn(created);

        StackResource r = resource("AWS::ApiGateway::RequestValidator", "Check");
        provisioner.provision(r, props("""
                {"RestApiId": "api-1", "Name": "body-only", "ValidateRequestBody": true}
                """), ctx());

        assertEquals("val-1", r.getPhysicalId());
        assertEquals("val-1", r.getAttributes().get("RequestValidatorId"));
        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.forClass(Map.class);
        verify(api).createRequestValidator(eq("us-east-1"), eq("api-1"), request.capture());
        assertEquals("body-only", request.getValue().get("name"));
        assertEquals(true, request.getValue().get("validateRequestBody"));
        assertEquals(false, request.getValue().get("validateRequestParameters"));

        provisioner.delete(r, "us-east-1");

        verify(api).deleteRequestValidator("us-east-1", "api-1", "val-1");
    }

    @Test
    void requestValidatorUpdateKeepsTheIdAndPatchesTheFlags() throws Exception {
        when(api.getRequestValidator("us-east-1", "api-1", "val-1")).thenReturn(new RequestValidator());
        StackResource r = resource("AWS::ApiGateway::RequestValidator", "Check");

        provisioner.provision(r, props("""
                {"RestApiId": "api-1", "Name": "body-only", "ValidateRequestParameters": true}
                """), ctx("val-1", props("""
                {"RestApiId": "api-1", "Name": "body-only", "ValidateRequestBody": true}
                """)));

        assertEquals("val-1", r.getPhysicalId());
        assertEquals("val-1", r.getAttributes().get("RequestValidatorId"));
        verify(api).updateRequestValidator("us-east-1", "api-1", "val-1", List.of(
                Map.of("op", "replace", "path", "/validateRequestBody", "value", "false"),
                Map.of("op", "replace", "path", "/validateRequestParameters", "value", "true")));
        verify(api, never()).createRequestValidator(anyString(), anyString(), anyMap());
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void failedUpdateRestoresTheModelDescriptionAndSchema() throws Exception {
        Model live = new Model();
        live.setDescription("old");
        live.setSchema("{\"type\":\"object\"}");
        when(api.getModel("us-east-1", "api-1", "Item")).thenReturn(live);
        StackResource r = resource("AWS::ApiGateway::Model", "Item");
        provisioner.provision(r, props("""
                {"RestApiId": "api-1", "Name": "Item", "Description": "new", "Schema": {"type": "string"}}
                """), ctx("Item", props("""
                {"RestApiId": "api-1", "Name": "Item", "Description": "old", "Schema": {"type": "object"}}
                """)));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(api).restoreModel("us-east-1", "api-1", "Item", "old", "{\"type\":\"object\"}");
        assertFalse(r.getAttributes().containsKey(CfnRollback.APIGW_MODEL_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void failedUpdateRestoresTheRequestValidatorFlags() throws Exception {
        RequestValidator live = new RequestValidator();
        live.setId("val-1");
        live.setValidateRequestBody(true);
        when(api.getRequestValidator("us-east-1", "api-1", "val-1")).thenReturn(live);
        StackResource r = resource("AWS::ApiGateway::RequestValidator", "Check");
        provisioner.provision(r, props("""
                {"RestApiId": "api-1", "Name": "body-only", "ValidateRequestParameters": true}
                """), ctx("val-1", props("""
                {"RestApiId": "api-1", "Name": "body-only", "ValidateRequestBody": true}
                """)));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(api).updateRequestValidator("us-east-1", "api-1", "val-1", List.of(
                Map.of("op", "replace", "path", "/validateRequestBody", "value", "true"),
                Map.of("op", "replace", "path", "/validateRequestParameters", "value", "false")));
        assertFalse(r.getAttributes().containsKey(CfnRollback.APIGW_VALIDATOR_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void failedUpdateDeletesTheModelItRecreatedBecauseThePriorWasGone() throws Exception {
        when(api.getModel("us-east-1", "api-1", "Item"))
                .thenThrow(new AwsException("NotFoundException", "Invalid model name specified", 404));
        StackResource r = resource("AWS::ApiGateway::Model", "Item");
        provisioner.provision(r, props("{\"RestApiId\": \"api-1\", \"Name\": \"Item\", \"Description\": \"new\"}"),
                ctx("Item", props("{\"RestApiId\": \"api-1\", \"Name\": \"Item\", \"Description\": \"old\"}")));
        verify(api).createModel(eq("us-east-1"), eq("api-1"), anyMap());

        assertTrue(provisioner.rollbackUpdate(r));

        verify(api).deleteModel("us-east-1", "api-1", "Item");
        assertEquals("Item", r.getPhysicalId());
    }

    @Test
    void failedUpdateDeletesTheRequestValidatorItRecreatedBecauseThePriorWasGone() throws Exception {
        when(api.getRequestValidator("us-east-1", "api-1", "val-1"))
                .thenThrow(new AwsException("NotFoundException", "Invalid Request Validator identifier", 404));
        RequestValidator created = new RequestValidator();
        created.setId("val-2");
        when(api.createRequestValidator(eq("us-east-1"), eq("api-1"), anyMap())).thenReturn(created);
        StackResource r = resource("AWS::ApiGateway::RequestValidator", "Check");
        provisioner.provision(r, props("{\"RestApiId\": \"api-1\", \"Name\": \"body-only\"}"),
                ctx("val-1", props("{\"RestApiId\": \"api-1\", \"Name\": \"body-only\"}")));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(api).deleteRequestValidator("us-east-1", "api-1", "val-2");
        assertEquals("val-1", r.getPhysicalId());
        assertEquals("val-1", r.getAttributes().get("RequestValidatorId"));
    }

    @Test
    void methodWithAKindNamedVerbIsDeletedAsAMethod() throws Exception {
        StackResource r = resource("AWS::ApiGateway::Method", "Custom");
        provisioner.provision(r, props("""
                {"RestApiId":"api-1","ResourceId":"res-1","HttpMethod":"MODEL","AuthorizationType":"NONE"}
                """), ctx());

        provisioner.delete(r, "us-east-1");

        verify(api).deleteMethod("us-east-1", "api-1", "res-1", "MODEL");
        verify(api, never()).deleteModel(anyString(), anyString(), anyString());
    }

    @Test
    void requestValidatorWithABooleanThatIsNotOneIsRefused() throws Exception {
        StackResource r = resource("AWS::ApiGateway::RequestValidator", "Check");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"RestApiId": "api-1", "Name": "x", "ValidateRequestBody": "invalid"}
                """), ctx()));

        verify(api, never()).createRequestValidator(anyString(), anyString(), anyMap());
    }

    @Test
    void methodProvisionsMockTemplatesAndCorsResponses() throws Exception {
        StackResource r = resource("AWS::ApiGateway::Method", "Options");
        provisioner.provision(r, props("""
                {"RestApiId":"api-1","ResourceId":"res-1","HttpMethod":"OPTIONS",
                 "MethodResponses":[{"StatusCode":"200","ResponseParameters":{
                   "method.response.header.Access-Control-Allow-Origin":true}}],
                 "Integration":{"Type":"MOCK","RequestTemplates":{
                   "application/json":"{\\\"statusCode\\\":200}"},
                   "IntegrationResponses":[{"StatusCode":"200","ResponseParameters":{
                     "method.response.header.Access-Control-Allow-Origin":"'*'"},
                     "ResponseTemplates":{"application/json":"{}"}}]}}
                """), ctx());

        verify(api).putMethodResponse("us-east-1", "api-1", "res-1", "OPTIONS", "200",
                Map.of("responseParameters", Map.of(
                        "method.response.header.Access-Control-Allow-Origin", true)));
        verify(api).putIntegration(eq("us-east-1"), eq("api-1"), eq("res-1"), eq("OPTIONS"),
                ArgumentMatchers.argThat(request -> Map.of(
                        "application/json", "{\"statusCode\":200}")
                        .equals(request.get("requestTemplates"))));
        verify(api).putIntegrationResponse(eq("us-east-1"), eq("api-1"), eq("res-1"), eq("OPTIONS"), eq("200"),
                ArgumentMatchers.argThat(request ->
                        Map.of("method.response.header.Access-Control-Allow-Origin", "'*'")
                                .equals(request.get("responseParameters"))
                        && Map.of("application/json", "{}").equals(request.get("responseTemplates"))));
    }

    @Test
    void deploymentPublishesDeploymentIdAndDeploysTheInlineStage() throws Exception {
        when(api.createDeployment(eq("us-east-1"), eq("api-1"), anyMap()))
                .thenReturn(new Deployment("dep-1", null, 0L));

        StackResource r = resource("AWS::ApiGateway::Deployment", "Dep");
        provisioner.provision(r, props("""
                {"RestApiId": "api-1", "StageName": "prod"}
                """), ctx());

        assertEquals("dep-1", r.getPhysicalId());
        assertEquals("dep-1", r.getAttributes().get("DeploymentId"));
        verify(api).deployStageForStack(eq("us-east-1"), eq("api-1"), anyMap(), isNull());
    }

    @Test
    void theInlineStageOfADeploymentTakesItsCertificateAndDocumentationVersion() throws Exception {
        when(api.createDeployment(anyString(), anyString(), anyMap()))
                .thenReturn(new Deployment("dep-1", "", System.currentTimeMillis()));
        provisioner.provision(resource("AWS::ApiGateway::Deployment", "Deployment"), props("""
                {"RestApiId": "api-1", "StageName": "prod",
                 "StageDescription": {"ClientCertificateId": "cert-1", "DocumentationVersion": "v1"}}
                """), ctx());

        verify(api).deployStageForStack(eq("us-east-1"), eq("api-1"),
                argThat(request -> "v1".equals(request.get("documentationVersion"))), eq("cert-1"));
    }

    @Test
    void aDeploymentWhoseInlineStageIsRefusedIsNotKept() throws Exception {
        when(api.createDeployment(eq("us-east-1"), eq("api-1"), anyMap()))
                .thenReturn(new Deployment("dep-1", null, 0L));
        doThrow(new AwsException("BadRequestException", "Invalid client certificate id specified", 400))
                .when(api).deployStageForStack(anyString(), anyString(), anyMap(), eq("gone"));
        StackResource r = resource("AWS::ApiGateway::Deployment", "Dep");
        JsonNode properties = props("""
                {"RestApiId": "api-1", "StageName": "prod", "StageDescription": {"ClientCertificateId": "gone"}}
                """);

        assertThrows(AwsException.class, () -> provisioner.provision(r, properties, ctx()));

        verify(api).deleteDeployment("us-east-1", "api-1", "dep-1");
        assertNull(r.getPhysicalId());
    }

    @Test
    void stageUsesTheStageNameAsPhysicalId() throws Exception {
        StackResource r = resource("AWS::ApiGateway::Stage", "Stage");
        provisioner.provision(r, props("""
                {"RestApiId": "api-1", "StageName": "prod", "DeploymentId": "dep-1"}
                """), ctx());

        assertEquals("prod", r.getPhysicalId());
        verify(api).createStage(eq("us-east-1"), eq("api-1"), anyMap(), isNull());
    }

    @Test
    void deleteRemovesTheRestApi() {
        provisioner.delete("AWS::ApiGateway::RestApi", "api-1", "us-east-1");
        verify(api).deleteRestApi("us-east-1", "api-1");
    }

    @Test
    void deleteOfAMethodWithNoRecordedLocationSplitsItsId() {
        // A method provisioned before locations were recorded has only its id. A custom API id can
        // contain hyphens, a resource id cannot.
        StackResource r = resource("AWS::ApiGateway::Method", "Get");
        r.setPhysicalId("my-api-d4e5f6-GET");

        provisioner.delete(r, "us-east-1");

        verify(api).deleteMethod("us-east-1", "my-api", "d4e5f6", "GET");
        verify(api, never()).deleteRestApi(anyString(), anyString());
    }

    @Test
    void deleteToleratesARestApiAlreadyGone() {
        doThrow(new AwsException("NotFoundException", "Invalid API id specified", 404))
                .when(api).deleteRestApi("us-east-1", "api-1");

        assertDoesNotThrow(() -> provisioner.delete("AWS::ApiGateway::RestApi", "api-1", "us-east-1"));
    }

    @Test
    void deletePropagatesAnUnexpectedRestApiError() {
        doThrow(new AwsException("TooManyRequestsException", "rate exceeded", 429))
                .when(api).deleteRestApi("us-east-1", "api-1");

        assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::ApiGateway::RestApi", "api-1", "us-east-1"));
    }

    private ProvisionContext ctx() {
        return ctx(null);
    }

    private static MethodConfig priorMethod() {
        MethodConfig method = new MethodConfig();
        method.setHttpMethod("GET");
        method.setAuthorizationType("NONE");
        method.setRequestModels(Map.of("application/json", "OldModel"));
        method.getMethodResponses().put("200", new MethodResponse("200",
                Map.of("method.response.header.X-Old", true)));
        Integration integration = new Integration();
        integration.setType("AWS");
        integration.setCredentials("role-a");
        integration.getIntegrationResponses().put("200", new IntegrationResponse("200", null,
                Map.of(), Map.of("application/json", "old-body")));
        method.setMethodIntegration(integration);
        return method;
    }

    private ProvisionContext ctx(String priorPhysicalId) {
        return ctx(priorPhysicalId, null);
    }

    private ProvisionContext ctx(String priorPhysicalId, JsonNode priorProperties) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveStringList(any())).thenAnswer(inv -> {
            List<String> values = new ArrayList<>();
            ((JsonNode) inv.getArgument(0)).forEach(value -> values.add(value.asString()));
            return values;
        });
        return priorProperties == null
                ? new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack", priorPhysicalId)
                : new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack", priorPhysicalId,
                        null, priorProperties);
    }

    /**
     * Runs an in-place update of api-1 that putRestApi accepts and whose re-applied name and
     * description then fail, and returns the attempted resource it leaves.
     */
    private StackResource updateWhoseReapplyFailsAfterItsDocumentWasApplied() throws Exception {
        RestApi existing = restApi("api-1", "shop", "v1", "REGIONAL");
        existingApi(existing);
        AwsException reapplyFailure = new AwsException("NotFoundException", "Invalid API id specified", 404);
        // The update's patch, the re-apply that fails, then the restore of the patch.
        when(api.updateRestApi(eq("us-east-1"), eq("api-1"), any()))
                .thenReturn(existing).thenThrow(reapplyFailure).thenReturn(existing);
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"Name": "shop", "Description": "v2", "Body": {"openapi": "3.0.1", "info": {"title": "other"}, "paths": {}}}
                """), ctx("api-1")));

        assertSame(reapplyFailure, failure);
        verify(api).putRestApi(eq("us-east-1"), eq("api-1"), eq("overwrite"), anyString());
        return r;
    }

    /** The resource a stack held for api-1 before the update, as the engine restores it. */
    private static StackResource committedRestApi(String apiId) {
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");
        r.setPhysicalId(apiId);
        r.getAttributes().put("RestApiId", apiId);
        r.getAttributes().put("RootResourceId", "root-1");
        return r;
    }

    /** Stubs what an in-place update of {@code existing} looks up and patches. */
    private void existingApi(RestApi existing) {
        when(api.getRestApi("us-east-1", existing.getId())).thenReturn(existing);
        when(api.updateRestApi(eq("us-east-1"), eq(existing.getId()), any())).thenReturn(existing);
        when(api.findRootResourceId("us-east-1", existing.getId())).thenReturn(Optional.of("root-1"));
    }

    private static RestApi restApi(String id, String name, String description, String endpointType,
                                   String... vpcEndpointIds) {
        RestApi restApi = new RestApi();
        restApi.setId(id);
        restApi.setName(name);
        restApi.setDescription(description);
        EndpointConfiguration endpoint = new EndpointConfiguration();
        endpoint.setTypes(List.of(EndpointType.valueOf(endpointType)));
        endpoint.setVpcEndpointIds(List.of(vpcEndpointIds));
        restApi.setEndpointConfiguration(endpoint);
        return restApi;
    }

    private static RestApi restApiWithSettings(List<String> binaryMediaTypes, String apiKeySource,
                                               Integer minimumCompressionSize) {
        RestApi restApi = restApi("api-1", "shop", null, "REGIONAL");
        restApi.setBinaryMediaTypes(binaryMediaTypes);
        restApi.setApiKeySource(apiKeySource);
        restApi.setMinimumCompressionSize(minimumCompressionSize);
        return restApi;
    }

    /** A patch operation as the provisioner builds one; unlike {@code Map.of}, it takes a null value. */
    private static Map<String, String> op(String op, String path, String value) {
        Map<String, String> operation = new HashMap<>();
        operation.put("op", op);
        operation.put("path", path);
        operation.put("value", value);
        return operation;
    }

    /** A Resource created as res-1 at /orders, then replaced by res-2 at /items. */
    private StackResource replacedResource() throws Exception {
        when(api.createResource(eq("us-east-1"), eq("api-1"), eq("root-1"), anyMap()))
                .thenReturn(apiResource("res-1", "root-1", "orders"), apiResource("res-2", "root-1", "items"));
        when(api.getResource("us-east-1", "api-1", "res-1")).thenReturn(apiResource("res-1", "root-1", "orders"));
        StackResource r = resource("AWS::ApiGateway::Resource", "Res");
        provisioner.provision(r, props("""
                {"RestApiId": "api-1", "ParentId": "root-1", "PathPart": "orders"}
                """), ctx());
        provisioner.provision(r, props("""
                {"RestApiId": "api-1", "ParentId": "root-1", "PathPart": "items"}
                """), ctx("res-1"));
        return r;
    }

    private static ApiGatewayResource apiResource(String id, String parentId, String pathPart) {
        ApiGatewayResource resource = new ApiGatewayResource();
        resource.setId(id);
        resource.setParentId(parentId);
        resource.setPathPart(pathPart);
        return resource;
    }

    private JsonNode props(String json) throws Exception {
        return mapper.readTree(json);
    }

    private static StackResource resource(String type, String logicalId) {
        StackResource r = new StackResource();
        r.setLogicalId(logicalId);
        r.setResourceType(type);
        r.setAttributes(new HashMap<>());
        return r;
    }
}
