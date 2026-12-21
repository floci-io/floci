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
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The provisioner's mechanics behind the AWS behavior the integration tests pin down: what a write
 * overwrote is kept and put back by a rollback, of an in-place update (measured on AWS: B6), a
 * replacement (measured on AWS: REP1, REP2, REP4) and a create (measured on AWS: V8).
 */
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
        ObjectNode newProps = props(OTHER_FN_ARN, policyDoc("Stmt1", OTHER_FN_ARN));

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
        ObjectNode newProps = props(OTHER_FN_ARN, policyDoc("ReplacedStmt", OTHER_FN_ARN));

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

    /** A target deleted outside the stack does not fail the delete (measured on AWS: D2). */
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

    /** The message form is AWS's (aws-emulator-evaluation-suite {@code check_create_resource_missing_required_property_rejected}). */
    @Test
    void missingRequiredPropertiesFailValidation() {
        ObjectNode missingPolicy = mapper.createObjectNode().put("ResourceArn", FN_ARN);
        AwsException noPolicy = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), missingPolicy, createCtx()));
        assertEquals("InvalidRequest", noPolicy.getErrorCode());
        assertEquals("Model validation failed (#: required key [PolicyDocument] not found)", noPolicy.getMessage());

        ObjectNode missingArn = mapper.createObjectNode();
        missingArn.set("PolicyDocument", policyDoc("Stmt1"));
        AwsException noArn = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), missingArn, createCtx()));
        assertEquals("InvalidRequest", noArn.getErrorCode());
        assertEquals("Model validation failed (#: required key [ResourceArn] not found)", noArn.getMessage());
    }

    /**
     * A stack an older Floci created before this type had a provisioner holds the dispatcher's stub, which names no
     * policy, so its delete touches none (upstream convention: Ec2KeyPairCfnProvisioner's delete).
     */
    @Test
    void deletingAStubFromBeforeThisProvisionerTouchesNoPolicy() {
        StackResource resource = resource();
        resource.setPhysicalId("FnPolicy-0a1b2c3d");
        resource.getAttributes().put("Arn", "arn:aws:stub:::FnPolicy");

        provisioner.delete(resource, REGION);

        verifyNoInteractions(lambda);
    }

    /**
     * An id without the stub's attributes is not a stub, so it still reaches Lambda, which refuses one that is not a
     * function ARN: Cloud Control's DeleteResource passes the caller's identifier here.
     */
    @Test
    void anIdThatIsNotAStubStillReachesLambda() {
        StackResource resource = resource();
        resource.setPhysicalId("FnPolicy-0a1b2c3d");

        provisioner.delete(resource, REGION);

        verify(lambda).deleteResourcePolicy(REGION, "FnPolicy-0a1b2c3d");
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
        return policyDoc(sid, FN_ARN);
    }

    /** A statement names its own target, as PutResourcePolicy requires (measured on AWS: C4). */
    private ObjectNode policyDoc(String sid, String resourceArn) {
        ObjectNode stmt = mapper.createObjectNode()
                .put("Sid", sid)
                .put("Effect", "Allow")
                .put("Action", "lambda:InvokeFunction")
                .put("Resource", resourceArn);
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
