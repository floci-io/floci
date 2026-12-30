package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.redshift.RedshiftDynamoDbZeroEtlConsumer;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.model.Integration;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.tags;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The integration provisioner over a mocked Redshift service and zero-ETL consumer. */
class RedshiftIntegrationCfnProvisionerTest {

    private static final String TYPE = "AWS::Redshift::Integration";
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String TABLE = "arn:aws:dynamodb:us-east-1:000000000000:table/orders";
    private static final String BUCKET = "arn:aws:s3:::lake";
    private static final String NAMESPACE = "arn:aws:redshift-serverless:us-east-1:000000000000:namespace/"
            + "8f3e0b52-6c1a-4f0e-9d7b-2a4c5e6f7a8b";
    private static final String OTHER_NAMESPACE = "arn:aws:redshift-serverless:us-east-1:000000000000:namespace/"
            + "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d";
    private static final String ARN = "arn:aws:redshift:us-east-1:000000000000:integration:"
            + "11111111-1111-4111-8111-111111111111";
    private static final String NEW_ARN = "arn:aws:redshift:us-east-1:000000000000:integration:"
            + "22222222-2222-4222-8222-222222222222";
    private static final String SNAPSHOT = RedshiftIntegrationCfnProvisioner.SNAPSHOT_ATTR;

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final RedshiftService redshift = mock(RedshiftService.class);
    private final RedshiftDynamoDbZeroEtlConsumer consumer = mock(RedshiftDynamoDbZeroEtlConsumer.class);
    private final RedshiftIntegrationCfnProvisioner provisioner =
            new RedshiftIntegrationCfnProvisioner(redshift, consumer);

    RedshiftIntegrationCfnProvisionerTest() {
        // CreateIntegration answers the integration it was asked for, polled when its source is a table.
        when(redshift.createIntegration(any(), any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            Integration created = integration(NEW_ARN, call.getArgument(0), call.getArgument(6));
            created.setSourceArn(call.getArgument(1));
            created.setPollingEnabled(TABLE.equals(call.getArgument(1)));
            return created;
        });
    }

    @Test
    void createSetsRefAndEverySchemaAttribute() {
        ObjectNode props = props("orders", TABLE, NAMESPACE).put("KMSKeyId", "alias/zero-etl");
        props.putObject("AdditionalEncryptionContext").put("team", "data");
        props.putArray("Tags").addObject().put("Key", "env").put("Value", "dev");
        StackResource resource = resource();

        provisioner.provision(resource, props, create("my-stack"));

        verify(redshift).createIntegration("orders", TABLE, NAMESPACE, "alias/zero-etl", null,
                Map.of("team", "data"), Map.of("env", "dev"), REGION);
        assertEquals(NEW_ARN, resource.getPhysicalId());
        assertEquals(Set.of("IntegrationArn", "CreateTime"), resource.getAttributes().keySet());
        assertEquals(NEW_ARN, resource.getAttributes().get("IntegrationArn"));
        assertEquals("2026-12-28T22:07:37.000049Z", resource.getAttributes().get("CreateTime"));
    }

    @Test
    void aTableSourceStartsItsPollAndABucketSourceDoesNot() {
        provisioner.provision(resource(), props("orders", TABLE, NAMESPACE), create("my-stack"));
        provisioner.provision(resource(), props("lake", BUCKET, NAMESPACE), create("my-stack"));

        ArgumentCaptor<Integration> polled = ArgumentCaptor.forClass(Integration.class);
        verify(consumer).startPolling(polled.capture());
        assertEquals(TABLE, polled.getValue().getSourceArn());
    }

    @Test
    void aTemplateWithoutANameGetsTheStacksGeneratedNameInLowerCaseWithNoRunOfHyphens() {
        ObjectNode unnamed = props("orders", TABLE, NAMESPACE);
        unnamed.remove("IntegrationName");

        provisioner.provision(resource(), unnamed, create("Data--Stack"));
        provisioner.provision(resource(), props("", TABLE, NAMESPACE), create("Data--Stack"));

        ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
        verify(redshift, times(2)).createIntegration(name.capture(), any(), any(), any(), any(),
                any(), any(), any());
        for (String generated : name.getAllValues()) {
            assertTrue(generated.matches("data-stack-orders-[0-9a-f]{12}"), generated);
        }
    }

    @Test
    void aTemplateTheServiceCannotTakeIsRefusedBeforeItIsCalled() {
        ObjectNode noSource = props("orders", TABLE, NAMESPACE);
        noSource.remove("SourceArn");
        ObjectNode noTarget = props("orders", TABLE, NAMESPACE);
        noTarget.remove("TargetArn");
        ObjectNode listContext = props("orders", TABLE, NAMESPACE);
        listContext.putArray("AdditionalEncryptionContext").add("team");

        assertEquals("AWS::Redshift::Integration requires SourceArn", refusal(noSource));
        assertEquals("AWS::Redshift::Integration requires TargetArn", refusal(noTarget));
        assertEquals("AWS::Redshift::Integration AdditionalEncryptionContext must be a map of strings",
                refusal(listContext));
        verify(redshift, never()).createIntegration(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void noValueLeavesOutTheContextEntryItStandsForOrTheWholeContext() {
        ObjectNode oneEntry = props("orders", TABLE, NAMESPACE);
        oneEntry.putObject("AdditionalEncryptionContext").putObject("team").put("Ref", "AWS::NoValue");
        ObjectNode wholeContext = props("lake", BUCKET, NAMESPACE);
        wholeContext.putObject("AdditionalEncryptionContext").put("Ref", "AWS::NoValue");

        provisioner.provision(resource(), oneEntry, ProvisionContexts.standalone(null, null));
        provisioner.provision(resource(), wholeContext, ProvisionContexts.standalone(null, null));

        verify(redshift).createIntegration("orders", TABLE, NAMESPACE, null, null, Map.of(), Map.of(), REGION);
        verify(redshift).createIntegration("lake", BUCKET, NAMESPACE, null, null, Map.of(), Map.of(), REGION);
    }

    @Test
    void aPollThatCannotStartDeletesTheIntegrationJustCreated() throws Exception {
        doThrow(new IllegalStateException("no timer")).when(consumer).startPolling(any());
        StackResource created = resource();

        assertThrows(IllegalStateException.class,
                () -> provisioner.provision(created, props("orders", TABLE, NAMESPACE), create("my-stack")));
        StackResource replaced = ProvisionContexts.provisionUpdate(provisioner, provisioned(ARN),
                props("orders-v2", TABLE, OTHER_NAMESPACE), update(ARN, props("orders", TABLE, NAMESPACE)));

        assertNull(created.getPhysicalId());
        assertTrue(created.getAttributes().isEmpty());
        assertEquals("CREATE_FAILED", replaced.getStatus());
        assertEquals(ARN, replaced.getPhysicalId());
        assertEquals(ARN, replaced.getAttributes().get("IntegrationArn"));
        verify(redshift, times(2)).deleteIntegration(NEW_ARN);
        verify(consumer, times(2)).stopPolling(NEW_ARN);
        verify(redshift, never()).deleteIntegration(ARN);
    }

    @Test
    void anUpdateRenamesInPlaceAndReconcilesTheTagsTheStackDeclared() throws Exception {
        stored(integration(ARN, "orders", Map.of("env", "dev", "team", "data", "manual", "kept")));
        StackResource resource = provisioned(ARN);

        provisioner.provision(resource, tagged(props("orders-v2", TABLE, NAMESPACE), Map.of("env", "prod")),
                update(ARN, tagged(props("orders", TABLE, NAMESPACE), tags("env", "dev", "team", "data"))));

        verify(redshift).modifyIntegration(ARN, "orders-v2", null);
        verify(redshift).deleteTags(ARN, List.of("team"));
        verify(redshift).createTags(ARN, Map.of("env", "prod"));
        verify(redshift, never()).createIntegration(any(), any(), any(), any(), any(), any(), any(), any());
        verify(consumer, never()).startPolling(any());
        assertEquals(ARN, resource.getPhysicalId());
        assertEquals(ARN, resource.getAttributes().get("IntegrationArn"));
    }

    @Test
    void anUpdateThatDropsTheNameOrLeavesItAloneRenamesNothing() throws Exception {
        stored(integration(ARN, "orders", Map.of()));
        ObjectNode unnamed = props("orders", TABLE, NAMESPACE);
        unnamed.remove("IntegrationName");

        provisioner.provision(provisioned(ARN), unnamed, update(ARN, props("orders", TABLE, NAMESPACE)));
        provisioner.provision(provisioned(ARN), props("orders", TABLE, NAMESPACE),
                update(ARN, props("orders", TABLE, NAMESPACE)));

        verify(redshift, never()).modifyIntegration(any(), any(), any());
        verify(redshift, never()).createIntegration(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aRolledBackInPlaceUpdateRestoresTheNameAndTheTags() throws Exception {
        Integration prior = integration(ARN, "orders", tags("env", "dev", "team", "data"));
        stored(prior);
        StackResource resource = provisioned(ARN);
        provisioner.provision(resource, tagged(props("orders-v2", TABLE, NAMESPACE), tags("env", "prod", "new", "tag")),
                update(ARN, tagged(props("orders", TABLE, NAMESPACE), tags("env", "dev", "team", "data"))));
        assertTrue(resource.getAttributes().containsKey(SNAPSHOT));
        when(redshift.modifyIntegration(ARN, "orders", null)).thenReturn(prior);
        when(redshift.listTagsForResource(ARN)).thenReturn(tags("env", "prod", "new", "tag"));

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(redshift).modifyIntegration(ARN, "orders", null);
        verify(redshift).deleteTags(ARN, List.of("new"));
        verify(redshift).createTags(ARN, tags("env", "dev", "team", "data"));
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
        assertEquals(ARN, resource.getPhysicalId());
    }

    @Test
    void aRefusedRenameLeavesTheTagsAloneAndRecordsNoSnapshot() throws Exception {
        stored(integration(ARN, "orders", Map.of("env", "dev")));
        when(redshift.modifyIntegration(ARN, "taken", null))
                .thenThrow(new AwsException("IntegrationAlreadyExistsFault", "taken", 400));
        StackResource resource = provisioned(ARN);

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource,
                tagged(props("taken", TABLE, NAMESPACE), Map.of("env", "prod")),
                update(ARN, tagged(props("orders", TABLE, NAMESPACE), Map.of("env", "dev")))));

        assertEquals("IntegrationAlreadyExistsFault", failure.getErrorCode());
        verify(redshift, never()).createTags(any(), any());
        verify(redshift, never()).deleteTags(any(), any());
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void anUpdateOfAnIntegrationDeletedOutsideTheStackFailsAsNotFound() throws Exception {
        when(redshift.describeIntegrations(eq(ARN), isNull(), isNull(), eq(List.of())))
                .thenThrow(new AwsException("IntegrationNotFoundFault", "gone", 404));
        StackResource resource = provisioned(ARN);

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource,
                props("orders-v2", TABLE, NAMESPACE), update(ARN, props("orders", TABLE, NAMESPACE))));

        assertEquals("IntegrationNotFoundFault", failure.getErrorCode());
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void aNewTargetReplacesTheIntegrationAndTheCommittedUpdateDeletesTheOldOne() throws Exception {
        ObjectNode unnamed = props("orders", TABLE, OTHER_NAMESPACE);
        unnamed.remove("IntegrationName");
        ObjectNode unnamedBefore = props("orders", TABLE, NAMESPACE);
        unnamedBefore.remove("IntegrationName");

        StackResource replaced = ProvisionContexts.provisionUpdate(provisioner, provisioned(ARN), unnamed,
                update(ARN, unnamedBefore));

        ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
        verify(redshift).createIntegration(name.capture(), eq(TABLE), eq(OTHER_NAMESPACE), isNull(), isNull(),
                eq(Map.of()), eq(Map.of()), eq(REGION));
        assertTrue(name.getValue().matches("my-stack-orders-[0-9a-f]{12}"), name.getValue());
        verify(redshift, never()).modifyIntegration(any(), any(), any());
        assertEquals(NEW_ARN, replaced.getPhysicalId());
        assertEquals(NEW_ARN, replaced.getAttributes().get("IntegrationArn"));
        assertTrue(provisioner.hasReplacementUpdate(replaced));
        assertEquals(ARN, provisioner.updateCleanupPhysicalId(replaced));
        verify(redshift, never()).deleteIntegration(any());

        provisioner.completeUpdate(replaced);

        verify(redshift).deleteIntegration(ARN);
        verify(consumer).stopPolling(ARN);
    }

    @Test
    void everyCreateOnlyPropertyReplaces() throws Exception {
        ObjectNode before = props("orders", TABLE, NAMESPACE).put("KMSKeyId", "alias/one");
        before.putObject("AdditionalEncryptionContext").put("team", "data");
        ObjectNode otherSource = before.deepCopy().put("SourceArn", BUCKET).put("IntegrationName", "lake");
        ObjectNode otherKey = before.deepCopy().put("KMSKeyId", "alias/two").put("IntegrationName", "rekeyed");
        ObjectNode otherContext = before.deepCopy().put("IntegrationName", "recontexted");
        otherContext.putObject("AdditionalEncryptionContext").put("team", "platform");

        for (ObjectNode changed : List.of(otherSource, otherKey, otherContext)) {
            StackResource replaced = ProvisionContexts.provisionUpdate(provisioner, provisioned(ARN), changed,
                    update(ARN, before));
            assertEquals(NEW_ARN, replaced.getPhysicalId(), changed.toString());
        }
        verify(redshift, never()).modifyIntegration(any(), any(), any());
    }

    @Test
    void aRolledBackReplacementDeletesTheNewIntegrationAndNamesTheOldOneAgain() throws Exception {
        StackResource replaced = ProvisionContexts.provisionUpdate(provisioner, provisioned(ARN),
                props("orders-v2", TABLE, OTHER_NAMESPACE), update(ARN, props("orders", TABLE, NAMESPACE)));
        assertEquals(NEW_ARN, replaced.getPhysicalId());

        assertTrue(provisioner.rollbackUpdate(replaced));

        assertEquals(ARN, replaced.getPhysicalId());
        assertEquals(ARN, replaced.getAttributes().get("IntegrationArn"));
        verify(redshift).deleteIntegration(NEW_ARN);
        verify(consumer).stopPolling(NEW_ARN);
        verify(redshift, never()).deleteIntegration(ARN);
    }

    @Test
    void aStubFromBeforeTheProvisionerExistedBecomesARealIntegration() throws Exception {
        StackResource stub = resource();
        stub.setPhysicalId("Orders-0a1b2c3d");
        stub.getAttributes().put("Arn", CfnResourceDispatcher.stubArn(REGION, "Orders"));

        provisioner.provision(stub, props("orders", TABLE, NAMESPACE),
                update("Orders-0a1b2c3d", props("orders", TABLE, NAMESPACE)));

        verify(redshift).createIntegration(eq("orders"), eq(TABLE), eq(NAMESPACE), any(), any(), any(), any(), any());
        verify(redshift, never()).describeIntegrations(any(), any(), any(), any());
        assertEquals(NEW_ARN, stub.getPhysicalId());
    }

    @Test
    void rollbackOfAnUpdateThatRecordedNothingIsNotHandled() {
        assertFalse(provisioner.rollbackUpdate(provisioned(ARN)));
    }

    @Test
    void deleteToleratesOnlyAMissingIntegrationAndStopsThePollUnlessTheDeleteFailed() {
        doThrow(new AwsException("IntegrationNotFoundFault", "gone", 404)).when(redshift).deleteIntegration("gone");
        doThrow(new AwsException("InternalFailure", "broken", 500)).when(redshift).deleteIntegration("broken");

        provisioner.delete(TYPE, ARN, REGION);
        assertDoesNotThrow(() -> provisioner.delete(TYPE, "gone", REGION));
        assertThrows(AwsException.class, () -> provisioner.delete(TYPE, "broken", REGION));

        verify(redshift).deleteIntegration(ARN);
        verify(consumer).stopPolling(ARN);
        verify(consumer).stopPolling("gone");
        verify(consumer, never()).stopPolling("broken");
    }

    @Test
    void createTimeCarriesMillisecondsAsASixDigitCountAsAwsHandlerDoes() {
        assertEquals("2026-12-28T22:07:37.000000Z", RedshiftIntegrationCfnProvisioner.createTime("2026-12-28T22:07:37Z"));
        assertEquals("2026-12-28T22:07:37.000123Z",
                RedshiftIntegrationCfnProvisioner.createTime("2026-12-28T22:07:37.123456789Z"));
        assertEquals("2026-01-02T03:04:05.000900Z", RedshiftIntegrationCfnProvisioner.createTime("2026-01-02T03:04:05.900Z"));
    }

    /** The message of the ValidationError {@code props} is refused with. */
    private String refusal(ObjectNode props) {
        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), props, create("my-stack")));
        assertEquals("ValidationError", refused.getErrorCode());
        return refused.getMessage();
    }

    /** The integration DescribeIntegrations answers with when the provisioner reads the one it updates. */
    private void stored(Integration integration) {
        when(redshift.describeIntegrations(eq(integration.getIntegrationArn()), isNull(), isNull(), eq(List.of())))
                .thenReturn(new RedshiftService.IntegrationPage(List.of(integration), null));
    }

    private static Integration integration(String arn, String name, Map<String, String> tags) {
        Integration integration = new Integration();
        integration.setIntegrationArn(arn);
        integration.setIntegrationName(name);
        integration.setCreateTime("2026-12-28T22:07:37.049Z");
        integration.setTags(tags);
        return integration;
    }

    private ObjectNode props(String name, String sourceArn, String targetArn) {
        return mapper.createObjectNode()
                .put("IntegrationName", name)
                .put("SourceArn", sourceArn)
                .put("TargetArn", targetArn);
    }

    private static ObjectNode tagged(ObjectNode props, Map<String, String> tags) {
        tags.forEach((key, value) -> props.withArray("Tags").addObject().put("Key", key).put("Value", value));
        return props;
    }

    private static StackResource resource() {
        StackResource resource = new StackResource();
        resource.setLogicalId("Orders");
        resource.setResourceType(TYPE);
        resource.setAttributes(new HashMap<>());
        return resource;
    }

    /** The resource as an earlier create left it. */
    private static StackResource provisioned(String arn) {
        StackResource resource = resource();
        resource.setPhysicalId(arn);
        resource.getAttributes().put("IntegrationArn", arn);
        resource.getAttributes().put("CreateTime", "2026-12-28T22:07:37.000049Z");
        return resource;
    }

    private static ProvisionContext create(String stackName) {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, ACCOUNT, stackName, null);
    }

    private static ProvisionContext update(String priorPhysicalId, ObjectNode priorProperties) throws Exception {
        return ProvisionContexts.update(REGION, ACCOUNT, "my-stack", priorPhysicalId, priorProperties.toString());
    }
}
