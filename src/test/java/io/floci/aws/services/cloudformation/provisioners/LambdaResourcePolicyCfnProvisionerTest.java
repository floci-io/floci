package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.lambda.LambdaService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LambdaResourcePolicyCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String FN_ARN = "arn:aws:lambda:us-east-1:000000000000:function:app-fn";
    private static final String OTHER_FN_ARN = "arn:aws:lambda:us-east-1:000000000000:function:other-fn";
    private static final String TYPE = "AWS::Lambda::ResourcePolicy";

    private final LambdaService lambda = mock(LambdaService.class);
    private final LambdaResourcePolicyCfnProvisioner provisioner = new LambdaResourcePolicyCfnProvisioner(lambda);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Test
    void createAppliesPolicyDocumentAndSetsPhysicalIdToCanonicalArn() {
        when(lambda.putResourcePolicy(eq(REGION), eq(FN_ARN), anyString())).thenReturn(FN_ARN);

        StackResource resource = resource();
        provisioner.provision(resource, props(FN_ARN, policyDoc("Stmt1")), createCtx());

        assertEquals(FN_ARN, resource.getPhysicalId());
        ArgumentCaptor<String> policyCaptor = ArgumentCaptor.captor();
        verify(lambda).putResourcePolicy(eq(REGION), eq(FN_ARN), policyCaptor.capture());
        assertTrue(policyCaptor.getValue().contains("\"Sid\":\"Stmt1\""));
        assertNull(resource.getAttributes().get(CfnRollback.CREATE_UNDO_SNAPSHOT_ATTR));

        provisioner.delete(resource, REGION);
        verify(lambda).deleteResourcePolicy(REGION, FN_ARN);
    }

    @Test
    void createOverPreexistingPolicyRestoresItWhenTheCreateIsRolledBack() {
        Map<String, Object> retained = Map.of(
                "Version", "2012-10-17",
                "Statement", List.of(Map.of(
                        "Sid", "RetainedPermission",
                        "Effect", "Allow",
                        "Principal", Map.of("Service", "sns.amazonaws.com"),
                        "Action", "lambda:InvokeFunction",
                        "Resource", FN_ARN)));
        when(lambda.getPolicy(REGION, FN_ARN, null)).thenReturn(Map.of("policy", retained));
        when(lambda.putResourcePolicy(eq(REGION), eq(FN_ARN), anyString())).thenReturn(FN_ARN);

        StackResource resource = resource();
        provisioner.provision(resource, props(FN_ARN, policyDoc("NewStmt")), createCtx());
        provisioner.delete(resource, REGION);

        ArgumentCaptor<String> policyCaptor = ArgumentCaptor.captor();
        verify(lambda, times(2)).putResourcePolicy(eq(REGION), eq(FN_ARN), policyCaptor.capture());
        assertTrue(policyCaptor.getAllValues().get(1).contains("\"Sid\":\"RetainedPermission\""));
        verify(lambda, times(0)).deleteResourcePolicy(REGION, FN_ARN);
        assertNull(resource.getAttributes().get(CfnRollback.CREATE_UNDO_SNAPSHOT_ATTR));
    }

    @Test
    void inPlaceUpdateSnapshotsPriorPolicyAndRollbackRestoresIt() {
        Map<String, Object> priorPolicy = Map.of(
                "Version", "2012-10-17",
                "Statement", List.of(Map.of(
                        "Sid", "PriorStmt",
                        "Effect", "Allow",
                        "Principal", Map.of("Service", "s3.amazonaws.com"),
                        "Action", "lambda:InvokeFunction",
                        "Resource", FN_ARN)));
        when(lambda.getPolicy(REGION, FN_ARN, null)).thenReturn(Map.of("policy", priorPolicy));
        when(lambda.putResourcePolicy(eq(REGION), eq(FN_ARN), anyString())).thenReturn(FN_ARN);

        StackResource resource = resource();
        resource.setPhysicalId(FN_ARN);
        ObjectNode priorProps = props(FN_ARN, policyDoc("PriorStmt"));
        ObjectNode newProps = props(FN_ARN, policyDoc("UpdatedStmt"));

        provisioner.provision(resource, newProps, updateCtx(FN_ARN, priorProps));

        assertEquals(FN_ARN, resource.getPhysicalId());
        assertTrue(provisioner.rollbackUpdate(resource));

        ArgumentCaptor<String> policyCaptor = ArgumentCaptor.captor();
        verify(lambda, times(2)).putResourcePolicy(eq(REGION), eq(FN_ARN), policyCaptor.capture());
        assertTrue(policyCaptor.getAllValues().get(0).contains("\"Sid\":\"UpdatedStmt\""));
        assertTrue(policyCaptor.getAllValues().get(1).contains("\"Sid\":\"PriorStmt\""));
    }

    @Test
    void replacementWritesNewPolicyAndSetsNewPhysicalId() {
        when(lambda.getPolicy(REGION, OTHER_FN_ARN, null))
                .thenThrow(new AwsException("ResourceNotFoundException", "none", 404));
        when(lambda.putResourcePolicy(eq(REGION), eq(OTHER_FN_ARN), anyString())).thenReturn(OTHER_FN_ARN);

        StackResource resource = resource();
        resource.setPhysicalId(FN_ARN);
        ObjectNode priorProps = props(FN_ARN, policyDoc("Stmt1"));
        ObjectNode newProps = props(OTHER_FN_ARN, policyDoc("Stmt1"));

        provisioner.provision(resource, newProps, updateCtx(FN_ARN, priorProps));

        assertEquals(OTHER_FN_ARN, resource.getPhysicalId());
        verify(lambda).putResourcePolicy(eq(REGION), eq(OTHER_FN_ARN), anyString());
    }

    @Test
    void nonNotFoundReadFailureOnUpdateRethrowsWithoutMutatingOrSnapshotting() {
        when(lambda.getPolicy(REGION, FN_ARN, null))
                .thenThrow(new AwsException("ServiceException", "backend unavailable", 500));

        StackResource resource = resource();
        resource.setPhysicalId(FN_ARN);
        ObjectNode priorProps = props(FN_ARN, policyDoc("PriorStmt"));
        ObjectNode newProps = props(FN_ARN, policyDoc("UpdatedStmt"));

        AwsException error = assertThrows(AwsException.class,
                () -> provisioner.provision(resource, newProps, updateCtx(FN_ARN, priorProps)));
        assertEquals("ServiceException", error.getErrorCode());
        verify(lambda, times(0)).putResourcePolicy(anyString(), anyString(), anyString());
        assertNull(resource.getAttributes().get(CfnRollback.LAMBDA_RESOURCE_POLICY_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void replacementRollbackRestoresPreexistingDestinationPolicyInsteadOfDeletingIt() {
        Map<String, Object> existingDestPolicy = Map.of(
                "Version", "2012-10-17",
                "Statement", List.of(Map.of(
                        "Sid", "ExistingDestStmt",
                        "Effect", "Allow",
                        "Principal", Map.of("Service", "events.amazonaws.com"),
                        "Action", "lambda:InvokeFunction",
                        "Resource", OTHER_FN_ARN)));
        when(lambda.getPolicy(REGION, OTHER_FN_ARN, null)).thenReturn(Map.of("policy", existingDestPolicy));
        when(lambda.putResourcePolicy(eq(REGION), eq(OTHER_FN_ARN), anyString())).thenReturn(OTHER_FN_ARN);

        StackResource resource = resource();
        resource.setPhysicalId(FN_ARN);
        ObjectNode priorProps = props(FN_ARN, policyDoc("Stmt1"));
        ObjectNode newProps = props(OTHER_FN_ARN, policyDoc("ReplacedStmt"));

        ProvisionContext ctx = updateCtx(FN_ARN, priorProps);
        provisioner.provision(resource, newProps, ctx);
        ReplacementCleanup.record(resource, ctx, Map.of());

        assertTrue(provisioner.rollbackUpdate(resource));
        assertEquals(FN_ARN, resource.getPhysicalId());

        ArgumentCaptor<String> policyCaptor = ArgumentCaptor.captor();
        verify(lambda, times(2)).putResourcePolicy(eq(REGION), eq(OTHER_FN_ARN), policyCaptor.capture());
        assertTrue(policyCaptor.getAllValues().get(0).contains("\"Sid\":\"ReplacedStmt\""));
        assertTrue(policyCaptor.getAllValues().get(1).contains("\"Sid\":\"ExistingDestStmt\""));
        verify(lambda, times(0)).deleteResourcePolicy(REGION, OTHER_FN_ARN);
    }

    @Test
    void deleteToleratesNotFoundAndPropagatesOtherErrors() {
        doThrow(new AwsException("ResourceNotFoundException", "not found", 404))
                .when(lambda).deleteResourcePolicy(REGION, FN_ARN);
        provisioner.delete(TYPE, FN_ARN, REGION);

        doThrow(new AwsException("ServiceException", "boom", 500))
                .when(lambda).deleteResourcePolicy(REGION, OTHER_FN_ARN);
        AwsException error = assertThrows(AwsException.class,
                () -> provisioner.delete(TYPE, OTHER_FN_ARN, REGION));
        assertEquals("ServiceException", error.getErrorCode());
    }

    @Test
    void missingRequiredPropertiesFailValidation() {
        ObjectNode missingPolicy = mapper.createObjectNode().put("ResourceArn", FN_ARN);
        assertThrows(AwsException.class, () -> provisioner.provision(resource(), missingPolicy, createCtx()));

        ObjectNode missingArn = mapper.createObjectNode();
        missingArn.set("PolicyDocument", policyDoc("Stmt1"));
        assertThrows(AwsException.class, () -> provisioner.provision(resource(), missingArn, createCtx()));
    }

    private StackResource resource() {
        StackResource resource = new StackResource();
        resource.setLogicalId("FnPolicy");
        resource.setResourceType(TYPE);
        return resource;
    }

    private ObjectNode props(String resourceArn, JsonNode policyDocument) {
        ObjectNode props = mapper.createObjectNode();
        props.put("ResourceArn", resourceArn);
        props.set("PolicyDocument", policyDocument);
        return props;
    }

    private ObjectNode policyDoc(String sid) {
        ObjectNode stmt = mapper.createObjectNode()
                .put("Sid", sid)
                .put("Effect", "Allow")
                .put("Action", "lambda:InvokeFunction")
                .put("Resource", FN_ARN);
        stmt.putObject("Principal").put("Service", "s3.amazonaws.com");
        ObjectNode doc = mapper.createObjectNode().put("Version", "2012-10-17");
        doc.putArray("Statement").add(stmt);
        return doc;
    }

    private ProvisionContext createCtx() {
        return new ProvisionContext(mockEngine(), REGION, "000000000000", "test-stack");
    }

    private ProvisionContext updateCtx(String priorPhysicalId, JsonNode priorProps) {
        return new ProvisionContext(mockEngine(), REGION, "000000000000", "test-stack",
                priorPhysicalId, event -> {}, priorProps);
    }

    private CloudFormationTemplateEngine mockEngine() {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.omitNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveJsonAttributeStrict(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : node.toString();
        });
        return engine;
    }
}
