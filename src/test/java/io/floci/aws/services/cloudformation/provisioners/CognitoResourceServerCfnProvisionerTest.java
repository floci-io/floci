package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.cognito.model.ResourceServer;
import io.floci.aws.services.cognito.model.ResourceServerScope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CognitoResourceServerCfnProvisionerTest {

    private static final String POOL = "us-east-1_original";
    private static final String NEW_POOL = "us-east-1_replacement";
    private static final String THIRD_POOL = "us-east-1_third";
    private static final String IDENTIFIER = "https://api.example.com";

    private final CognitoService cognito = mock(CognitoService.class);
    private final CognitoResourceServerCfnProvisioner provisioner = new CognitoResourceServerCfnProvisioner(cognito);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ProvisionContext ctx(String priorId) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(invocation -> {
            JsonNode node = invocation.getArgument(0);
            return node == null || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(invocation -> invocation.getArgument(0));
        return new ProvisionContext(engine, "us-east-1", "000000000000", "test-stack", priorId);
    }

    private ProvisionContext intrinsicContext() {
        CloudFormationTemplateEngine engine = CloudFormationTemplateEngine.standalone(
                "000000000000", "us-east-1", "test-stack", mapper, null);
        return new ProvisionContext(engine, "us-east-1", "000000000000", "test-stack");
    }

    private ObjectNode properties(String poolId, String identifier, String name) {
        ObjectNode properties = mapper.createObjectNode();
        if (poolId != null) {
            properties.put("UserPoolId", poolId);
        }
        if (identifier != null) {
            properties.put("Identifier", identifier);
        }
        if (name != null) {
            properties.put("Name", name);
        }
        return properties;
    }

    private StackResource resource(String identifier, String poolId) {
        StackResource resource = new StackResource();
        resource.setLogicalId("ApiResourceServer");
        resource.setResourceType("AWS::Cognito::UserPoolResourceServer");
        resource.setPhysicalId(identifier);
        resource.setAttributes(new HashMap<>());
        if (poolId != null) {
            resource.getAttributes().put("__FlociResourceServerPoolId", poolId);
        }
        return resource;
    }

    private void oweCleanup(StackResource resource, String poolId, String identifier,
                            boolean retainable, int attempts) {
        ObjectNode cleanup = mapper.createObjectNode().put("region", "us-east-1");
        cleanup.putArray("displaced").addObject()
                .put("physicalId", mapper.createArrayNode().add(poolId).add(identifier).toString())
                .put("resourceType", resource.getResourceType())
                .put("region", "us-east-1")
                .put("retainable", retainable)
                .put("cleanupAttempts", attempts);
        resource.getAttributes().put(CfnRollback.REPLACEMENT_CLEANUP_ATTR, cleanup.toString());
    }

    private static ResourceServer server(String poolId, String identifier, String name) {
        ResourceServer server = new ResourceServer();
        server.setUserPoolId(poolId);
        server.setIdentifier(identifier);
        server.setName(name);
        ResourceServerScope scope = new ResourceServerScope();
        scope.setScopeName("read");
        scope.setScopeDescription("Read access");
        server.setScopes(List.of(scope));
        return server;
    }


    @Test
    void servesResourceServerType() {
        assertEquals(Set.of("AWS::Cognito::UserPoolResourceServer"), provisioner.resourceTypes());
    }

    @Test
    void createsResourceServerWithResolvedScopesAndSetsRefAndPoolTracking() {
        ObjectNode properties = properties(POOL, IDENTIFIER, "Example API");
        ObjectNode scope = properties.putArray("Scopes").addObject();
        scope.put("ScopeName", "read");
        scope.put("ScopeDescription", "Read access");
        StackResource resource = resource(null, null);

        provisioner.provision(resource, properties, ctx(null));

        ArgumentCaptor<List<ResourceServerScope>> scopes = ArgumentCaptor.forClass(List.class);
        verify(cognito).createResourceServer(eq(POOL), eq(IDENTIFIER), eq("Example API"), scopes.capture());
        assertEquals("read", scopes.getValue().getFirst().getScopeName());
        assertEquals("Read access", scopes.getValue().getFirst().getScopeDescription());
        assertEquals(IDENTIFIER, resource.getPhysicalId());
        assertEquals(POOL, resource.getAttributes().get("__FlociResourceServerPoolId"));
        assertFalse(resource.getAttributes().containsKey("Identifier"));
        assertFalse(resource.getAttributes().containsKey("Name"));
        assertFalse(resource.getAttributes().containsKey("UserPoolId"));
    }

    private StackResource stub() {
        StackResource resource = resource("ApiResourceServer-1a2b3c4d", null);
        resource.getAttributes().put("Arn", CfnResourceDispatcher.stubArn("us-east-1", resource.getLogicalId()));
        return resource;
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "{}", "\"invalid\""})
    void rejectsPresentMalformedCleanupEntriesBeforeDeletingAnything(String entries) throws Exception {
        StackResource resource = resource(IDENTIFIER, POOL);
        ObjectNode cleanup = mapper.createObjectNode();
        cleanup.set("displaced", mapper.readTree(entries));
        resource.getAttributes().put(CfnRollback.REPLACEMENT_CLEANUP_ATTR, cleanup.toString());

        assertThrows(IllegalStateException.class, () -> provisioner.completeDeleteCleanup(resource));

        verifyNoInteractions(cognito);
    }

    @Test
    void migratesDispatcherStubByCreatingTheServerWithoutOwingTheFakeIdADelete() {
        StackResource resource = stub();

        provisioner.provision(resource, properties(POOL, IDENTIFIER, "API"), ctx(resource.getPhysicalId()));

        verify(cognito).createResourceServer(POOL, IDENTIFIER, "API", List.of());
        verify(cognito, never()).describeResourceServer(any(), any());
        assertEquals(IDENTIFIER, resource.getPhysicalId());
        assertEquals(POOL, resource.getAttributes().get("__FlociResourceServerPoolId"));
        assertFalse(resource.getAttributes().containsKey("Arn"));
        assertTrue(provisioner.retainsFailedUpdateState(resource));
        assertFalse(provisioner.hasReplacementUpdate(resource));
        assertNull(provisioner.updateCleanupPhysicalId(resource));

        provisioner.completeUpdate(resource);

        assertFalse(provisioner.retainsFailedUpdateState(resource));
        verify(cognito, never()).deleteResourceServer(any(), any());
    }

    @Test
    void rollingBackStubMigrationRestoresTheFakeIdentityAndDeletesOnlyTheCreatedServer() {
        StackResource resource = stub();
        String fakeId = resource.getPhysicalId();
        provisioner.provision(resource, properties(POOL, IDENTIFIER, "API"), ctx(fakeId));

        assertTrue(provisioner.rollbackUpdate(resource));

        assertEquals(fakeId, resource.getPhysicalId());
        assertEquals(CfnResourceDispatcher.stubArn("us-east-1", resource.getLogicalId()),
                resource.getAttributes().get("Arn"));
        assertFalse(resource.getAttributes().containsKey("__FlociResourceServerPoolId"));
        assertFalse(provisioner.hasReplacementUpdate(resource));
        assertFalse(provisioner.retainsFailedUpdateState(resource));
        verify(cognito).deleteResourceServer(POOL, IDENTIFIER);
        verify(cognito, never()).deleteResourceServer(any(), eq(fakeId));
    }

    @Test
    void failedStubRollbackPreservesTheCreatedOrphanAndItsBudgetWhenPreviousMetadataIsRestored() {
        StackResource previous = stub();
        StackResource attempted = stub();
        String fakeId = previous.getPhysicalId();
        provisioner.provision(attempted, properties(POOL, IDENTIFIER, "API"), ctx(fakeId));
        doThrow(new IllegalStateException("retry"))
                .when(cognito).deleteResourceServer(POOL, IDENTIFIER);

        assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(attempted));
        assertEquals(fakeId, attempted.getPhysicalId());
        ReplacementCleanup.mergeDisplaced(previous, attempted);

        assertEquals(fakeId, previous.getPhysicalId());
        assertEquals(IDENTIFIER, provisioner.updateCleanupPhysicalId(previous));
        for (int attempt = 1; attempt <= 3; attempt++) {
            UpdateCleanupResult result = provisioner.completeDeleteCleanup(previous);
            assertFalse(result.complete());
            assertEquals(IDENTIFIER, result.previousPhysicalId());
            assertEquals(attempt, result.attempts());
        }
        provisioner.clearDeleteCleanup(previous);
        assertFalse(provisioner.hasReplacementUpdate(previous));
        assertFalse(previous.getAttributes().containsKey("__FlociResourceServerPoolId"));
        assertEquals(fakeId, previous.getPhysicalId());

        provisioner.completeDeleteCleanup(previous);
        provisioner.delete(previous, "us-east-1");

        verify(cognito, times(4)).deleteResourceServer(POOL, IDENTIFIER);
        verify(cognito, never()).deleteResourceServer(any(), eq(fakeId));
    }

    @Test
    void rejectsMissingRequiredPropertiesAndMalformedScopesBeforeCallingCognito() {
        assertThrows(AwsException.class, () -> provisioner.provision(resource(null, null),
                properties(null, IDENTIFIER, "API"), ctx(null)));
        assertThrows(AwsException.class, () -> provisioner.provision(resource(null, null),
                properties(POOL, null, "API"), ctx(null)));
        assertThrows(AwsException.class, () -> provisioner.provision(resource(null, null),
                properties(POOL, IDENTIFIER, null), ctx(null)));
        ObjectNode invalid = properties(POOL, IDENTIFIER, "API");
        invalid.putArray("Scopes").addObject().put("ScopeName", "read");
        assertThrows(AwsException.class, () -> provisioner.provision(resource(null, null), invalid, ctx(null)));
        verifyNoInteractions(cognito);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsNullScopesBeforeCreateOrUpdate(boolean update) {
        ObjectNode properties = properties(POOL, IDENTIFIER, "Changed API");
        properties.putNull("Scopes");
        StackResource resource = resource(update ? IDENTIFIER : null, update ? POOL : null);
        HashMap<String, String> priorAttributes = new HashMap<>(resource.getAttributes());
        String priorPhysicalId = resource.getPhysicalId();
        if (update) {
            when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(server(POOL, IDENTIFIER, "Original API"));
        }

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource, properties,
                ctx(update ? IDENTIFIER : null)));

        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals(priorPhysicalId, resource.getPhysicalId());
        assertEquals(priorAttributes, resource.getAttributes());
        verifyNoInteractions(cognito);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replacesExternallyDeletedServerBeforeCleaningItsOldAddress(boolean changePool) {
        String targetPool = changePool ? NEW_POOL : POOL;
        String targetIdentifier = changePool ? IDENTIFIER : "https://replacement.example.com";
        StackResource resource = resource(IDENTIFIER, POOL);
        when(cognito.describeResourceServer(POOL, IDENTIFIER))
                .thenThrow(new AwsException("ResourceNotFoundException", "old server was deleted", 400));
        doThrow(new AwsException("ResourceNotFoundException", "old server was deleted", 400))
                .when(cognito).deleteResourceServer(POOL, IDENTIFIER);

        provisioner.provision(resource, properties(targetPool, targetIdentifier, "Replacement API"), ctx(IDENTIFIER));

        verify(cognito).createResourceServer(targetPool, targetIdentifier, "Replacement API", List.of());
        verify(cognito, never()).describeResourceServer(POOL, IDENTIFIER);
        verify(cognito, never()).deleteResourceServer(POOL, IDENTIFIER);
        assertEquals(targetIdentifier, resource.getPhysicalId());
        assertEquals(targetPool, resource.getAttributes().get("__FlociResourceServerPoolId"));
        assertTrue(provisioner.hasReplacementUpdate(resource));
        assertTrue(provisioner.completeUpdate(resource).complete());
        verify(cognito).deleteResourceServer(POOL, IDENTIFIER);
        verify(cognito, never()).deleteResourceServer(targetPool, targetIdentifier);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsConditionallyResolvedNullScopesWithoutChangingResourceMetadata(boolean update) throws Exception {
        ObjectNode properties = properties(POOL, IDENTIFIER, "Changed API");
        properties.set("Scopes", mapper.readTree("""
                {"Fn::If": ["IncludeScopes", {"Ref": "AWS::NoValue"}, null]}
                """));
        StackResource resource = resource(update ? IDENTIFIER : null, update ? POOL : null);
        resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, "previous rollback failure");
        HashMap<String, String> priorAttributes = new HashMap<>(resource.getAttributes());
        ProvisionContext initial = intrinsicContext();
        ProvisionContext context = new ProvisionContext(initial.engine(), initial.region(), initial.accountId(),
                initial.stackName(), update ? IDENTIFIER : null);

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource, properties, context));

        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals(update ? IDENTIFIER : null, resource.getPhysicalId());
        assertEquals(priorAttributes, resource.getAttributes());
        verifyNoInteractions(cognito);
    }

    @Test
    void aMissingServerStillFailsAnUpdateAtTheSameAddress() {
        StackResource resource = resource(IDENTIFIER, POOL);
        HashMap<String, String> priorAttributes = new HashMap<>(resource.getAttributes());
        AwsException missing = new AwsException("ResourceNotFoundException", "server was deleted", 400);
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenThrow(missing);

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource,
                properties(POOL, IDENTIFIER, "Changed API"), ctx(IDENTIFIER)));

        assertEquals(missing, failure);
        assertEquals(IDENTIFIER, resource.getPhysicalId());
        assertEquals(priorAttributes, resource.getAttributes());
        verify(cognito, never()).createResourceServer(any(), any(), any(), any());
        verify(cognito, never()).updateResourceServer(any(), any(), any(), any());
        verify(cognito, never()).deleteResourceServer(any(), any());
    }

    @Test
    void aFailedReplacementCreateLeavesThePriorAddressAndMetadataUnchanged() {
        StackResource resource = resource(IDENTIFIER, POOL);
        HashMap<String, String> priorAttributes = new HashMap<>(resource.getAttributes());
        AwsException failure = new AwsException("InternalErrorException", "replacement creation failed", 500);
        when(cognito.createResourceServer(NEW_POOL, IDENTIFIER, "Replacement API", List.of())).thenThrow(failure);

        assertEquals(failure, assertThrows(AwsException.class, () -> provisioner.provision(resource,
                properties(NEW_POOL, IDENTIFIER, "Replacement API"), ctx(IDENTIFIER))));

        assertEquals(IDENTIFIER, resource.getPhysicalId());
        assertEquals(priorAttributes, resource.getAttributes());
        verify(cognito, never()).describeResourceServer(any(), any());
        verify(cognito, never()).deleteResourceServer(any(), any());
    }

    @Test
    void replacementRollbackRestoresTheMissingOldAddressAndDeletesOnlyTheNewServer() {
        StackResource resource = resource(IDENTIFIER, POOL);
        resource.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        HashMap<String, String> priorAttributes = new HashMap<>(resource.getAttributes());
        when(cognito.describeResourceServer(POOL, IDENTIFIER))
                .thenThrow(new AwsException("ResourceNotFoundException", "old server was deleted", 400));

        provisioner.provision(resource, properties(NEW_POOL, IDENTIFIER, "Replacement API"), ctx(IDENTIFIER));

        assertTrue(provisioner.rollbackUpdate(resource));
        assertEquals(IDENTIFIER, resource.getPhysicalId());
        assertEquals(priorAttributes, resource.getAttributes());
        verify(cognito).deleteResourceServer(NEW_POOL, IDENTIFIER);
        verify(cognito, never()).describeResourceServer(POOL, IDENTIFIER);
        verify(cognito, never()).deleteResourceServer(POOL, IDENTIFIER);
        verify(cognito, never()).createResourceServer(eq(POOL), any(), any(), any());
        verify(cognito, never()).updateResourceServer(any(), any(), any(), any());
    }

    @Test
    void conditionallyOmittedScopesCreateAnEmptyScopeList() throws Exception {
        ObjectNode properties = properties(POOL, IDENTIFIER, "Example API");
        properties.set("Scopes", mapper.readTree("""
                {"Fn::If": ["IncludeScopes", [{"ScopeName": "read", "ScopeDescription": "Access"}],
                    {"Ref": "AWS::NoValue"}]}
                """));

        provisioner.provision(resource(null, null), properties, intrinsicContext());

        verify(cognito).createResourceServer(POOL, IDENTIFIER, "Example API", List.of());
    }

    @Test
    void conditionallyOmittedScopeEntriesPreserveTheOtherScopes() throws Exception {
        ObjectNode properties = properties(POOL, IDENTIFIER, "Example API");
        properties.set("Scopes", mapper.readTree("""
                [{"ScopeName": "read", "ScopeDescription": "Access"},
                    {"Fn::If": ["IncludeWrite", {"ScopeName": "write", "ScopeDescription": "Write access"},
                        {"Ref": "AWS::NoValue"}]}]
                """));

        provisioner.provision(resource(null, null), properties, intrinsicContext());

        ArgumentCaptor<List<ResourceServerScope>> scopes = ArgumentCaptor.forClass(List.class);
        verify(cognito).createResourceServer(eq(POOL), eq(IDENTIFIER), eq("Example API"), scopes.capture());
        assertEquals(1, scopes.getValue().size());
        assertEquals("read", scopes.getValue().getFirst().getScopeName());
    }

    @Test
    void anOmittedEntryInsideAConditionalScopeListCreatesNoScopes() throws Exception {
        ObjectNode properties = properties(POOL, IDENTIFIER, "Example API");
        properties.set("Scopes", mapper.readTree("""
                {"Fn::If": ["UseOtherScopes", [],
                    [{"Fn::If": ["IncludeScopes", {"ScopeName": "read", "ScopeDescription": "Access"},
                        {"Ref": "AWS::NoValue"}]}]]}
                """));

        provisioner.provision(resource(null, null), properties, intrinsicContext());

        verify(cognito).createResourceServer(POOL, IDENTIFIER, "Example API", List.of());
    }

    @Test
    void literalEmptyStringsAndInvalidScopeEntriesAreNotOmitted() throws Exception {
        for (String scopes : List.of("\"\"", "[\"\"]", "[null]", "[false]", "[{}]",
                "[{\"ScopeName\":\"\",\"ScopeDescription\":\"Access\"}]")) {
            ObjectNode properties = properties(POOL, IDENTIFIER, "Example API");
            properties.set("Scopes", mapper.readTree(scopes));

            assertThrows(AwsException.class, () ->
                    provisioner.provision(resource(null, null), properties, intrinsicContext()), scopes);
        }
        verifyNoInteractions(cognito);
    }

    @Test
    void aFailedLaterUpdateCannotRollBackUsingAnOlderSnapshot() {
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(server(POOL, IDENTIFIER, "Old API"));
        StackResource resource = resource(IDENTIFIER, POOL);
        provisioner.provision(resource, properties(POOL, IDENTIFIER, "Committed API"), ctx(IDENTIFIER));
        assertTrue(provisioner.completeUpdate(resource).complete());
        provisioner.clearUpdate(resource);

        assertThrows(AwsException.class, () -> provisioner.provision(resource,
                properties(POOL, IDENTIFIER, null), ctx(IDENTIFIER)));

        assertFalse(resource.getAttributes().containsKey("__FlociResourceServerUpdate"));
        assertFalse(provisioner.rollbackUpdate(resource));
        verify(cognito, never()).updateResourceServer(eq(POOL), eq(IDENTIFIER), eq("Old API"), any());
    }

    @Test
    void unchangedIdentityUpdatesInPlaceAndRollbackRestoresNameAndScopes() {
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(server(POOL, IDENTIFIER, "Old API"));
        StackResource resource = resource(IDENTIFIER, POOL);

        provisioner.provision(resource, properties(POOL, IDENTIFIER, "New API"), ctx(IDENTIFIER));

        verify(cognito).updateResourceServer(POOL, IDENTIFIER, "New API", List.of());
        verify(cognito, never()).createResourceServer(any(), any(), any(), any());
        assertFalse(provisioner.hasReplacementUpdate(resource));
        assertTrue(provisioner.rollbackUpdate(resource));
        ArgumentCaptor<List<ResourceServerScope>> restored = ArgumentCaptor.forClass(List.class);
        verify(cognito).updateResourceServer(eq(POOL), eq(IDENTIFIER), eq("Old API"), restored.capture());
        assertEquals("read", restored.getValue().getFirst().getScopeName());
        assertEquals(POOL, resource.getAttributes().get("__FlociResourceServerPoolId"));
    }

    @Test
    void aPendingRollbackIsRetriedBeforeAnotherAttemptCanReplaceItsSnapshot() {
        ResourceServer original = server(POOL, IDENTIFIER, "Old API");
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(original);
        StackResource resource = resource(IDENTIFIER, POOL);
        provisioner.provision(resource, properties(POOL, IDENTIFIER, "New API"), ctx(IDENTIFIER));
        doThrow(new AwsException("InternalErrorException", "restore failed", 500))
                .when(cognito).updateResourceServer(eq(POOL), eq(IDENTIFIER), eq("Old API"), any());
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(resource));
        String pending = resource.getAttributes().get("__FlociResourceServerUpdate");
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(server(POOL, IDENTIFIER, "New API"));

        assertThrows(RuntimeException.class, () -> provisioner.provision(resource,
                properties(POOL, IDENTIFIER, "Third API"), ctx(IDENTIFIER)));
        assertEquals(pending, resource.getAttributes().get("__FlociResourceServerUpdate"));
        verify(cognito, never()).updateResourceServer(eq(POOL), eq(IDENTIFIER), eq("Third API"), any());

        doReturn(original).when(cognito).updateResourceServer(eq(POOL), eq(IDENTIFIER), eq("Old API"), any());
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(original);
        provisioner.provision(resource, properties(POOL, IDENTIFIER, "Third API"), ctx(IDENTIFIER));
        assertTrue(provisioner.rollbackUpdate(resource));
        assertFalse(provisioner.retainsFailedUpdateState(resource));
    }

    @Test
    void cleanupOfASkippedResourceCannotClearItsPendingRollbackSnapshot() {
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(server(POOL, IDENTIFIER, "Old API"));
        StackResource resource = resource(IDENTIFIER, POOL);
        provisioner.provision(resource, properties(POOL, IDENTIFIER, "New API"), ctx(IDENTIFIER));
        doThrow(new AwsException("InternalErrorException", "restore failed", 500))
                .when(cognito).updateResourceServer(eq(POOL), eq(IDENTIFIER), eq("Old API"), any());
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(resource));
        resource.setStatus("UPDATE_FAILED");
        String pending = resource.getAttributes().get("__FlociResourceServerUpdate");

        assertThrows(IllegalStateException.class, () -> provisioner.completeUpdate(resource));

        assertEquals(pending, resource.getAttributes().get("__FlociResourceServerUpdate"));
    }

    /**
     * A replacement whose rollback could not delete it stays owed. A later update reaches the
     * resource server only once ContinueUpdateRollback skipped it, and rolling back that update's
     * failed attempt restores its own snapshot instead of retrying the orphan's delete.
     */
    @Test
    void aFailedAttemptAfterASkippedRollbackRestoresItsSnapshotAndLeavesTheOrphanOwed() {
        StackResource resource = resource(IDENTIFIER, POOL);
        provisioner.provision(resource, properties(NEW_POOL, IDENTIFIER, "Replacement API"), ctx(IDENTIFIER));
        doThrow(new AwsException("InternalErrorException", "delete failed", 500)).doNothing()
                .when(cognito).deleteResourceServer(NEW_POOL, IDENTIFIER);
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(resource));
        assertEquals(POOL, resource.getAttributes().get("__FlociResourceServerPoolId"));
        assertTrue(provisioner.hasReplacementUpdate(resource));
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(server(POOL, IDENTIFIER, "Old API"));
        doThrow(new AwsException("InternalErrorException", "update failed", 500))
                .when(cognito).updateResourceServer(eq(POOL), eq(IDENTIFIER), eq("New API"), any());

        assertThrows(AwsException.class, () -> provisioner.provision(resource,
                properties(POOL, IDENTIFIER, "New API"), ctx(IDENTIFIER)));
        assertTrue(provisioner.rollbackUpdate(resource));

        verify(cognito).updateResourceServer(eq(POOL), eq(IDENTIFIER), eq("Old API"), any());
        assertFalse(provisioner.retainsFailedUpdateState(resource));
        verify(cognito, times(1)).deleteResourceServer(NEW_POOL, IDENTIFIER);
        assertTrue(provisioner.hasReplacementUpdate(resource));
    }

    @Test
    void aRecoveredReplacementUsesTheRestoredIdentityForTheNextAttempt() {
        String replacementIdentifier = "https://replacement.example.com";
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(server(POOL, IDENTIFIER, "Old API"));
        StackResource resource = resource(IDENTIFIER, POOL);
        provisioner.provision(resource, properties(NEW_POOL, replacementIdentifier, "New API"), ctx(IDENTIFIER));

        provisioner.provision(resource, properties(POOL, IDENTIFIER, "Third API"), ctx(replacementIdentifier));

        verify(cognito).deleteResourceServer(NEW_POOL, replacementIdentifier);
        verify(cognito).updateResourceServer(POOL, IDENTIFIER, "Third API", List.of());
        verify(cognito, never()).createResourceServer(eq(POOL), eq(IDENTIFIER), any(), any());
        assertEquals(POOL, resource.getAttributes().get("__FlociResourceServerPoolId"));
        assertEquals(IDENTIFIER, resource.getPhysicalId());
        assertTrue(provisioner.rollbackUpdate(resource));
        verify(cognito).updateResourceServer(eq(POOL), eq(IDENTIFIER), eq("Old API"), any());
    }

    @Test
    void deletionCleanupKeepsAPendingSnapshotWhenDeletingTheManagedServerFails() {
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(server(POOL, IDENTIFIER, "Old API"));
        StackResource resource = resource(IDENTIFIER, POOL);
        provisioner.provision(resource, properties(POOL, IDENTIFIER, "New API"), ctx(IDENTIFIER));
        resource.setStatus("UPDATE_FAILED");
        String pending = resource.getAttributes().get("__FlociResourceServerUpdate");

        provisioner.completeDeleteCleanup(resource);
        provisioner.clearDeleteCleanup(resource);
        assertEquals(pending, resource.getAttributes().get("__FlociResourceServerUpdate"));
        doThrow(new AwsException("InternalErrorException", "delete failed", 500))
                .doNothing().when(cognito).deleteResourceServer(POOL, IDENTIFIER);
        assertThrows(AwsException.class, () -> provisioner.delete(resource, "us-east-1"));
        assertEquals(pending, resource.getAttributes().get("__FlociResourceServerUpdate"));

        provisioner.delete(resource, "us-east-1");

        assertFalse(provisioner.retainsFailedUpdateState(resource));
        verify(cognito, times(2)).deleteResourceServer(POOL, IDENTIFIER);
    }

    @Test
    void changingPoolReplacesEvenWhenRefIdentifierIsUnchanged() {
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(server(POOL, IDENTIFIER, "Old API"));
        StackResource resource = resource(IDENTIFIER, POOL);

        provisioner.provision(resource, properties(NEW_POOL, IDENTIFIER, "New API"), ctx(IDENTIFIER));

        verify(cognito).createResourceServer(NEW_POOL, IDENTIFIER, "New API", List.of());
        assertEquals(IDENTIFIER, resource.getPhysicalId());
        assertEquals(NEW_POOL, resource.getAttributes().get("__FlociResourceServerPoolId"));
        assertTrue(provisioner.hasReplacementUpdate(resource));
        assertEquals(IDENTIFIER, provisioner.updateCleanupPhysicalId(resource));
        assertTrue(provisioner.completeUpdate(resource).complete());
        verify(cognito).deleteResourceServer(POOL, IDENTIFIER);
        verify(cognito, never()).deleteResourceServer(NEW_POOL, IDENTIFIER);
    }

    @Test
    void aReplacementKeepsTheEnginesChangesOnTheCleanupContext() {
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(server(POOL, IDENTIFIER, "Old API"));
        StackResource resource = resource(IDENTIFIER, POOL);
        ProvisionContext engineContext = CarriedChanges.withEngineStatement(ctx(IDENTIFIER));
        ObjectNode desired = properties(NEW_POOL, IDENTIFIER, "New API");

        ProvisionContext recorded = CarriedChanges.contextRecorded(
                () -> provisioner.provision(resource, desired, engineContext));

        assertSame(CarriedChanges.ENGINE_STATEMENT, recorded.changes("AWS::Cognito::UserPoolResourceServer", null));
    }

    @Test
    void retainingAReplacementDoesNotDeleteThePriorResource() {
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(server(POOL, IDENTIFIER, "Old API"));
        StackResource resource = resource(IDENTIFIER, POOL);
        resource.setUpdateReplacePolicy("Retain");
        provisioner.provision(resource, properties(NEW_POOL, IDENTIFIER, "New API"), ctx(IDENTIFIER));

        assertNull(provisioner.updateCleanupPhysicalId(resource));
        assertTrue(provisioner.completeUpdate(resource).complete());
        verify(cognito, never()).deleteResourceServer(any(), any());
    }

    @Test
    void replacementRollbackRestoresPriorIdentityAndDeletesOnlyTheNewServer() {
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(server(POOL, IDENTIFIER, "Old API"));
        StackResource resource = resource(IDENTIFIER, POOL);
        provisioner.provision(resource, properties(NEW_POOL, IDENTIFIER, "New API"), ctx(IDENTIFIER));

        assertTrue(provisioner.rollbackUpdate(resource));

        assertEquals(POOL, resource.getAttributes().get("__FlociResourceServerPoolId"));
        verify(cognito).deleteResourceServer(NEW_POOL, IDENTIFIER);
        verify(cognito, never()).deleteResourceServer(POOL, IDENTIFIER);
    }

    @Test
    void deleteUsesStoredPoolAndOnlyToleratesAlreadyMissingServers() {
        StackResource resource = resource(IDENTIFIER, POOL);
        doThrow(new AwsException("ResourceNotFoundException", "gone", 400))
                .when(cognito).deleteResourceServer(POOL, IDENTIFIER);
        provisioner.delete(resource, "us-east-1");
        verify(cognito).deleteResourceServer(POOL, IDENTIFIER);

        StackResource failing = resource(IDENTIFIER, POOL);
        doThrow(new AwsException("InternalError", "storage unavailable", 500))
                .when(cognito).deleteResourceServer(POOL, IDENTIFIER);
        assertThrows(AwsException.class, () -> provisioner.delete(failing, "us-east-1"));
    }

    @Test
    void committedReplacementAbandonsOldServerAfterThreeCleanupFailures() throws Exception {
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(server(POOL, IDENTIFIER, "Old API"));
        StackResource resource = resource(IDENTIFIER, POOL);
        provisioner.provision(resource, properties(NEW_POOL, IDENTIFIER, "New API"), ctx(IDENTIFIER));
        doThrow(new AwsException("InternalError", "storage unavailable", 500))
                .when(cognito).deleteResourceServer(POOL, IDENTIFIER);

        for (int attempt = 1; attempt <= 3; attempt++) {
            UpdateCleanupResult result = provisioner.completeUpdate(resource);
            assertFalse(result.complete());
            assertEquals(attempt, result.attempts());
        }
        provisioner.clearUpdate(resource);
        assertFalse(resource.getAttributes().containsKey(CfnRollback.REPLACEMENT_CLEANUP_ATTR));
        assertFalse(provisioner.retainsFailedUpdateState(resource),
                "A committed replacement must not be rolled back by a later update");

        when(cognito.describeResourceServer(NEW_POOL, IDENTIFIER))
                .thenReturn(server(NEW_POOL, IDENTIFIER, "New API"));
        provisioner.provision(resource, properties(NEW_POOL, IDENTIFIER, "Third API"), ctx(IDENTIFIER));

        JsonNode snapshot = mapper.readTree(resource.getAttributes().get("__FlociResourceServerUpdate"));
        assertEquals(NEW_POOL, snapshot.path("poolId").asString());
        assertEquals("New API", snapshot.path("name").asString());
        assertEquals("read", snapshot.path("scopes").get(0).path("scopeName").asString());
        assertFalse(snapshot.has("replacement"));
        assertFalse(resource.getAttributes().containsKey(CfnRollback.REPLACEMENT_CLEANUP_ATTR));
        assertEquals(NEW_POOL, resource.getAttributes().get("__FlociResourceServerPoolId"));
        assertEquals(IDENTIFIER, resource.getPhysicalId());
        verify(cognito, times(3)).deleteResourceServer(POOL, IDENTIFIER);
        verify(cognito, never()).deleteResourceServer(NEW_POOL, IDENTIFIER);
        verify(cognito, never()).createResourceServer(eq(POOL), any(), any(), any());
        verify(cognito).createResourceServer(NEW_POOL, IDENTIFIER, "New API", List.of());
        verify(cognito).updateResourceServer(NEW_POOL, IDENTIFIER, "Third API", List.of());

        assertTrue(provisioner.rollbackUpdate(resource));
        ArgumentCaptor<List<ResourceServerScope>> restored = ArgumentCaptor.forClass(List.class);
        verify(cognito).updateResourceServer(eq(NEW_POOL), eq(IDENTIFIER), eq("New API"), restored.capture());
        assertEquals("read", restored.getValue().getFirst().getScopeName());
        assertEquals(NEW_POOL, resource.getAttributes().get("__FlociResourceServerPoolId"));
        verify(cognito, never()).deleteResourceServer(NEW_POOL, IDENTIFIER);
    }

    @Test
    void exhaustedRollbackCleanupIsAbandonedBeforeRetryingCurrentDeletion() {
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(server(POOL, IDENTIFIER, "Old API"));
        StackResource resource = resource(IDENTIFIER, POOL);
        provisioner.provision(resource, properties(NEW_POOL, IDENTIFIER, "New API"), ctx(IDENTIFIER));
        doThrow(new AwsException("InternalError", "storage unavailable", 500))
                .when(cognito).deleteResourceServer(NEW_POOL, IDENTIFIER);
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(resource));

        for (int attempt = 1; attempt <= 3; attempt++) {
            UpdateCleanupResult result = provisioner.completeDeleteCleanup(resource);
            assertFalse(result.complete());
            assertEquals(attempt, result.attempts());
        }
        provisioner.clearDeleteCleanup(resource);
        provisioner.clearUpdate(resource);
        assertFalse(resource.getAttributes().containsKey(CfnRollback.REPLACEMENT_CLEANUP_ATTR));
        assertEquals(POOL, resource.getAttributes().get("__FlociResourceServerPoolId"));

        doNothing().when(cognito).deleteResourceServer(NEW_POOL, IDENTIFIER);
        assertFalse(provisioner.completeDeleteCleanup(resource).applicable());
        provisioner.delete(resource, "us-east-1");
        verify(cognito, times(4)).deleteResourceServer(NEW_POOL, IDENTIFIER);
        verify(cognito).deleteResourceServer(POOL, IDENTIFIER);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void exhaustedCleanupHooksDoNotRetryHistoricalDeletion(boolean deleting) {
        StackResource resource = resource(IDENTIFIER, POOL);
        oweCleanup(resource, NEW_POOL, IDENTIFIER, false, 3);
        doThrow(new AwsException("InternalErrorException", "historical deletion must not be retried", 500))
                .when(cognito).deleteResourceServer(NEW_POOL, IDENTIFIER);

        UpdateCleanupResult result = deleting ? provisioner.completeDeleteCleanup(resource)
                : provisioner.completeUpdate(resource);

        assertTrue(result.applicable());
        assertFalse(result.complete());
        assertEquals(3, result.attempts());
        verifyNoInteractions(cognito);
        if (deleting) {
            provisioner.clearDeleteCleanup(resource);
        } else {
            provisioner.clearUpdate(resource);
        }
        assertFalse(resource.getAttributes().containsKey(CfnRollback.REPLACEMENT_CLEANUP_ATTR));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2, 3})
    void failedProvisionPreservesHistoricalCleanupWithoutSpendingItsBudget(int attempts) throws Exception {
        StackResource previous = resource(IDENTIFIER, POOL);
        oweCleanup(previous, NEW_POOL, IDENTIFIER, false, attempts);
        StackResource attempted = resource(IDENTIFIER, POOL);
        attempted.getAttributes().putAll(previous.getAttributes());
        AwsException currentFailure = new AwsException("ResourceNotFoundException", "current server missing", 400);
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenThrow(currentFailure);

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(attempted,
                properties(POOL, IDENTIFIER, "Retry API"), ctx(IDENTIFIER)));
        ReplacementCleanup.mergeDisplaced(previous, attempted);

        assertEquals(currentFailure, failure);
        JsonNode carried = mapper.readTree(previous.getAttributes().get(CfnRollback.REPLACEMENT_CLEANUP_ATTR))
                .path("displaced").get(0);
        assertEquals(attempts, carried.path("cleanupAttempts").asInt());
        assertEquals(mapper.createArrayNode().add(NEW_POOL).add(IDENTIFIER),
                mapper.readTree(carried.path("physicalId").asString()));
        verify(cognito, never()).deleteResourceServer(any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void clearingDeleteCleanupPreservesPendingSnapshotAndUnspentBudget(boolean exhausted) throws Exception {
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(server(POOL, IDENTIFIER, "Old API"));
        StackResource resource = resource(IDENTIFIER, POOL);
        provisioner.provision(resource, properties(POOL, IDENTIFIER, "New API"), ctx(IDENTIFIER));
        String pending = resource.getAttributes().get("__FlociResourceServerUpdate");
        oweCleanup(resource, NEW_POOL, IDENTIFIER, false, exhausted ? 3 : 2);

        provisioner.clearDeleteCleanup(resource);

        assertEquals(pending, resource.getAttributes().get("__FlociResourceServerUpdate"));
        if (exhausted) {
            assertFalse(resource.getAttributes().containsKey(CfnRollback.REPLACEMENT_CLEANUP_ATTR));
        } else {
            JsonNode debt = mapper.readTree(resource.getAttributes().get(CfnRollback.REPLACEMENT_CLEANUP_ATTR))
                    .path("displaced").get(0);
            assertEquals(2, debt.path("cleanupAttempts").asInt());
        }
        doThrow(new AwsException("InternalErrorException", "current deletion failed", 500))
                .doNothing().when(cognito).deleteResourceServer(POOL, IDENTIFIER);
        assertThrows(AwsException.class, () -> provisioner.delete(resource, "us-east-1"));
        assertEquals(pending, resource.getAttributes().get("__FlociResourceServerUpdate"));
        provisioner.delete(resource, "us-east-1");
        assertFalse(provisioner.retainsFailedUpdateState(resource));
        verify(cognito, times(2)).deleteResourceServer(POOL, IDENTIFIER);
        verify(cognito, never()).deleteResourceServer(NEW_POOL, IDENTIFIER);
    }

    @Test
    void aPartiallyAppliedUpdateKeepsTheSnapshotForRollback() {
        ResourceServer stored = server(POOL, IDENTIFIER, "Old API");
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(stored);
        doAnswer(invocation -> {
            stored.setName("New API");
            throw new AwsException("InternalErrorException", "write failed", 500);
        }).when(cognito).updateResourceServer(POOL, IDENTIFIER, "New API", List.of());
        StackResource resource = resource(IDENTIFIER, POOL);

        assertThrows(AwsException.class, () -> provisioner.provision(resource,
                properties(POOL, IDENTIFIER, "New API"), ctx(IDENTIFIER)));

        assertTrue(provisioner.retainsFailedUpdateState(resource));
        assertTrue(provisioner.rollbackUpdate(resource));
        verify(cognito).updateResourceServer(eq(POOL), eq(IDENTIFIER), eq("Old API"), any());
        assertFalse(provisioner.retainsFailedUpdateState(resource));
    }

    @Test
    void failedReplacementRollbackKeepsCleanupTrackingOnTheRestoredResource() {
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(server(POOL, IDENTIFIER, "Old API"));
        StackResource attempted = resource(IDENTIFIER, POOL);
        provisioner.provision(attempted, properties(NEW_POOL, IDENTIFIER, "New API"), ctx(IDENTIFIER));
        doThrow(new AwsException("InternalErrorException", "delete failed", 500))
                .when(cognito).deleteResourceServer(NEW_POOL, IDENTIFIER);

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(attempted));

        StackResource restored = resource(IDENTIFIER, POOL);
        ReplacementCleanup.mergeDisplaced(restored, attempted);
        assertEquals(POOL, restored.getAttributes().get("__FlociResourceServerPoolId"));
        assertTrue(restored.getAttributes().containsKey(CfnRollback.REPLACEMENT_CLEANUP_ATTR));
        assertFalse(provisioner.completeDeleteCleanup(restored).complete());
        verify(cognito, never()).deleteResourceServer(POOL, IDENTIFIER);
    }

    @Test
    void successfulProvisionDefersHistoricalCleanupUntilCommit() {
        StackResource resource = resource(IDENTIFIER, POOL);
        oweCleanup(resource, NEW_POOL, IDENTIFIER, false, 2);
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(server(POOL, IDENTIFIER, "Old API"));

        provisioner.provision(resource, properties(POOL, IDENTIFIER, "Retry API"), ctx(IDENTIFIER));

        verify(cognito, never()).deleteResourceServer(any(), any());
        assertTrue(provisioner.hasReplacementUpdate(resource));
        assertTrue(provisioner.completeUpdate(resource).complete());
        verify(cognito).deleteResourceServer(NEW_POOL, IDENTIFIER);
        verify(cognito, never()).deleteResourceServer(POOL, IDENTIFIER);
        assertFalse(provisioner.hasReplacementUpdate(resource));
    }

    @Test
    void rejectedPropertiesPreserveHistoricalCleanupWithoutCallingCognito() throws Exception {
        StackResource previous = resource(IDENTIFIER, POOL);
        oweCleanup(previous, NEW_POOL, IDENTIFIER, false, 2);
        StackResource attempted = resource(IDENTIFIER, POOL);
        attempted.getAttributes().putAll(previous.getAttributes());

        assertThrows(AwsException.class, () -> provisioner.provision(attempted,
                properties(POOL, IDENTIFIER, null), ctx(IDENTIFIER)));
        ReplacementCleanup.mergeDisplaced(previous, attempted);

        JsonNode carried = mapper.readTree(previous.getAttributes().get(CfnRollback.REPLACEMENT_CLEANUP_ATTR))
                .path("displaced").get(0);
        assertEquals(2, carried.path("cleanupAttempts").asInt());
        assertEquals(mapper.createArrayNode().add(NEW_POOL).add(IDENTIFIER),
                mapper.readTree(carried.path("physicalId").asString()));
        verifyNoInteractions(cognito);
    }

    @Test
    void validatesSchemaBoundsBeforeCallingCognito() {
        assertThrows(AwsException.class, () -> provisioner.provision(resource(null, null),
                properties(POOL, "contains a space", "API"), ctx(null)));
        assertThrows(AwsException.class, () -> provisioner.provision(resource(null, null),
                properties(POOL, IDENTIFIER, "n".repeat(257)), ctx(null)));
        ObjectNode invalidScope = properties(POOL, IDENTIFIER, "API");
        invalidScope.putArray("Scopes").addObject().put("ScopeName", "read/all").put("ScopeDescription", "Access");
        assertThrows(AwsException.class, () -> provisioner.provision(resource(null, null), invalidScope, ctx(null)));
        ObjectNode tooMany = properties(POOL, IDENTIFIER, "API");
        for (int index = 0; index < 101; index++) {
            tooMany.withArray("Scopes").addObject().put("ScopeName", "s" + index).put("ScopeDescription", "Access");
        }
        assertThrows(AwsException.class, () -> provisioner.provision(resource(null, null), tooMany, ctx(null)));
        verifyNoInteractions(cognito);
    }

    @Test
    void anUpdateUsesTheManagedAddressAndSnapshotsTheOutOfBandConfiguration() throws Exception {
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(server(POOL, IDENTIFIER, "Out of band API"));
        StackResource resource = resource(IDENTIFIER, POOL);

        provisioner.provision(resource, properties(POOL, IDENTIFIER, "Template API"), ctx(IDENTIFIER));

        verify(cognito).updateResourceServer(POOL, IDENTIFIER, "Template API", List.of());
        verify(cognito, never()).createResourceServer(any(), any(), any(), any());
        JsonNode snapshot = mapper.readTree(resource.getAttributes().get("__FlociResourceServerUpdate"));
        assertEquals(POOL, snapshot.path("poolId").asString());
        assertEquals(IDENTIFIER, snapshot.path("identifier").asString());
        assertEquals("Out of band API", snapshot.path("name").asString());
        assertFalse(snapshot.has("incarnationId"));
    }

    @Test
    void snapshotRestorationUsesTheManagedAddressAfterAnOutOfBandChange() {
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(server(POOL, IDENTIFIER, "Old API"));
        StackResource resource = resource(IDENTIFIER, POOL);
        provisioner.provision(resource, properties(POOL, IDENTIFIER, "New API"), ctx(IDENTIFIER));
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(server(POOL, IDENTIFIER, "Out of band API"));

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(cognito).updateResourceServer(eq(POOL), eq(IDENTIFIER), eq("Old API"), any());
        assertFalse(provisioner.retainsFailedUpdateState(resource));
    }

    @Test
    void savedInPlaceSnapshotRestoresNameScopesAndAddress() {
        StackResource resource = resource(IDENTIFIER, POOL);
        ObjectNode snapshot = mapper.createObjectNode().put("poolId", POOL).put("identifier", IDENTIFIER)
                .put("name", "Original API");
        snapshot.putArray("scopes").addObject().put("scopeName", "read").put("scopeDescription", "Read access");
        resource.getAttributes().put("__FlociResourceServerUpdate", snapshot.toString());

        assertTrue(provisioner.rollbackUpdate(resource));

        ArgumentCaptor<List<ResourceServerScope>> restored = ArgumentCaptor.forClass(List.class);
        verify(cognito).updateResourceServer(eq(POOL), eq(IDENTIFIER), eq("Original API"), restored.capture());
        assertEquals("read", restored.getValue().getFirst().getScopeName());
        assertFalse(provisioner.retainsFailedUpdateState(resource));
        provisioner.delete(resource, "us-east-1");
        verify(cognito).deleteResourceServer(POOL, IDENTIFIER);
    }

    @Test
    void consecutivePoolReplacementsKeepAnIdentifierContainingAddressDelimiters() {
        String identifier = "https://api.example.com|resource";
        when(cognito.describeResourceServer(POOL, identifier)).thenReturn(server(POOL, identifier, "First API"));
        when(cognito.describeResourceServer(NEW_POOL, identifier)).thenReturn(server(NEW_POOL, identifier, "Second API"));
        StackResource resource = resource(identifier, POOL);

        provisioner.provision(resource, properties(NEW_POOL, identifier, "Second API"), ctx(identifier));
        assertEquals(identifier, provisioner.updateCleanupPhysicalId(resource));
        assertEquals(identifier, provisioner.completeUpdate(resource).previousPhysicalId());
        provisioner.clearUpdate(resource);
        provisioner.provision(resource, properties(THIRD_POOL, identifier, "Third API"), ctx(identifier));
        assertEquals(identifier, provisioner.completeUpdate(resource).previousPhysicalId());
        provisioner.clearUpdate(resource);

        assertEquals(identifier, resource.getPhysicalId());
        assertEquals(THIRD_POOL, resource.getAttributes().get("__FlociResourceServerPoolId"));
        assertFalse(resource.getAttributes().containsKey("UserPoolId"));
        verify(cognito).deleteResourceServer(POOL, identifier);
        verify(cognito).deleteResourceServer(NEW_POOL, identifier);
        verify(cognito, never()).deleteResourceServer(THIRD_POOL, identifier);
        assertFalse(provisioner.hasReplacementUpdate(resource));
    }

    @Test
    void rollbackFailureFlushesTheRestoredAddressBeforeRetryingAnotherReplacement() {
        when(cognito.describeResourceServer(POOL, IDENTIFIER)).thenReturn(server(POOL, IDENTIFIER, "Old API"));
        StackResource resource = resource(IDENTIFIER, POOL);
        provisioner.provision(resource, properties(NEW_POOL, IDENTIFIER, "Second API"), ctx(IDENTIFIER));
        doThrow(new AwsException("InternalErrorException", "rollback deletion failed", 500))
                .doNothing().when(cognito).deleteResourceServer(NEW_POOL, IDENTIFIER);

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(resource));
        assertEquals(IDENTIFIER, resource.getPhysicalId());
        assertEquals(POOL, resource.getAttributes().get("__FlociResourceServerPoolId"));
        assertFalse(provisioner.retainsFailedUpdateState(resource));
        assertTrue(provisioner.hasReplacementUpdate(resource));

        provisioner.provision(resource, properties(THIRD_POOL, IDENTIFIER, "Third API"), ctx(IDENTIFIER));
        assertTrue(provisioner.completeUpdate(resource).complete());
        provisioner.clearUpdate(resource);

        assertEquals(IDENTIFIER, resource.getPhysicalId());
        assertEquals(THIRD_POOL, resource.getAttributes().get("__FlociResourceServerPoolId"));
        verify(cognito, times(2)).deleteResourceServer(NEW_POOL, IDENTIFIER);
        verify(cognito).deleteResourceServer(POOL, IDENTIFIER);
        verify(cognito, never()).deleteResourceServer(THIRD_POOL, IDENTIFIER);
        verify(cognito, never()).createResourceServer(eq(POOL), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3})
    void sharedCleanupPreservesItsRemainingAttemptBudget(int attempts) {
        StackResource resource = resource(IDENTIFIER, POOL);
        oweCleanup(resource, NEW_POOL, IDENTIFIER, false, attempts);
        doThrow(new AwsException("InternalErrorException", "historical deletion failed", 500))
                .when(cognito).deleteResourceServer(NEW_POOL, IDENTIFIER);

        UpdateCleanupResult result = provisioner.completeDeleteCleanup(resource);

        assertEquals(3, result.attempts());
        assertEquals(IDENTIFIER, result.previousPhysicalId());
        assertFalse(result.complete());
        provisioner.clearDeleteCleanup(resource);
        assertFalse(provisioner.completeDeleteCleanup(resource).applicable());
        verify(cognito, times(attempts == 2 ? 1 : 0)).deleteResourceServer(NEW_POOL, IDENTIFIER);
        verify(cognito, never()).deleteResourceServer(POOL, IDENTIFIER);
        assertEquals(IDENTIFIER, resource.getPhysicalId());
        assertEquals(POOL, resource.getAttributes().get("__FlociResourceServerPoolId"));
    }

    @Test
    void sharedRetainableCleanupKeepsTheOldPoolWhileAnOrphanStillGetsDeleted() {
        StackResource retained = resource(IDENTIFIER, POOL);
        retained.setUpdateReplacePolicy("Retain");
        oweCleanup(retained, NEW_POOL, IDENTIFIER, true, 2);
        assertNull(provisioner.updateCleanupPhysicalId(retained));
        assertTrue(provisioner.completeDeleteCleanup(retained).complete());
        provisioner.clearDeleteCleanup(retained);
        verify(cognito, never()).deleteResourceServer(NEW_POOL, IDENTIFIER);

        StackResource orphan = resource(IDENTIFIER, POOL);
        orphan.setUpdateReplacePolicy("Retain");
        oweCleanup(orphan, THIRD_POOL, IDENTIFIER, false, 0);
        assertEquals(IDENTIFIER, provisioner.updateCleanupPhysicalId(orphan));
        assertTrue(provisioner.completeDeleteCleanup(orphan).complete());
        verify(cognito).deleteResourceServer(THIRD_POOL, IDENTIFIER);
    }
}
