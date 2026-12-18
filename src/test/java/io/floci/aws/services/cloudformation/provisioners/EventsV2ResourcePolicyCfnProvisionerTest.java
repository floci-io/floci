package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Service;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Service.BusPolicy;
import io.floci.aws.services.eventbridgev2.model.EventBusV2;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.Optional;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The event bus resource policy provisioner over a mocked EventBridge V2 service, in us-east-1. */
class EventsV2ResourcePolicyCfnProvisionerTest {
    private static final String REGION = "us-east-1";
    private static final String BUS = "arn:aws:events:us-east-1:000000000000:event-busv2/orders/abcdefghijklmnopqrstuvwxy";
    private static final String OTHER = "arn:aws:events:us-east-1:000000000000:event-busv2/billing/abcdefghijklmnopqrstuvwxy";
    private static final String SNAPSHOT = CfnRollback.EVENTS_V2_RESOURCE_POLICY_UPDATE_SNAPSHOT_ATTR;
    private static final String TYPE = "AWS::EventsV2::ResourcePolicy";
    private static final String STORED = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
    private static final String KEPT = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"s1\"}]}";
    private static final JsonNode POLICY = props(BUS);

    private final EventBridgeV2Service service = mock(EventBridgeV2Service.class);
    private final EventsV2ResourcePolicyCfnProvisioner provisioner = new EventsV2ResourcePolicyCfnProvisioner(service);

    @Test
    void aCreateStoresTheTemplatesDocumentCreateOnlyAndExposesTheRevision() {
        busExists(BUS);
        when(service.putResourcePolicy(any(), eq(REGION))).thenReturn(new BusPolicy(BUS, "default", KEPT, "rev-1"));
        StackResource resource = resource();

        provisioner.provision(resource, POLICY, standalone(null, null));

        verify(service).putResourcePolicy(argThat(request -> BUS.equals(request.path("ResourceArn").asString())
                && "NO_POLICY".equals(request.path("ExpectedRevisionId").asString())
                && "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"s1\"}]}"
                        .equals(request.path("PolicyDocument").asString())), eq(REGION));
        assertEquals(BUS, resource.getPhysicalId());
        assertEquals("rev-1", resource.getAttributes().get("RevisionId"));
    }

    @Test
    void aCreateForAMissingBusFailsAsAResourceThatDoesNotExist() {
        when(service.findEventBus(BUS, REGION)).thenReturn(Optional.empty());

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), POLICY, standalone(null, null)));

        assertEquals("Resource does not exist", refused.getMessage());
        verify(service, never()).putResourcePolicy(any(), anyString());
    }

    @Test
    void aCreateForABusThatHasAPolicyFailsAsAlreadyExists() {
        busExists(BUS);
        when(service.putResourcePolicy(any(), eq(REGION)))
                .thenThrow(new AwsException("ConflictException", "conflict", 409));

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), POLICY, standalone(null, null)));

        assertEquals("AlreadyExists", refused.getErrorCode());
        assertEquals("Resource of type '" + TYPE + "' with identifier '" + BUS + "' already exists.",
                refused.getMessage());
    }

    @Test
    void aRevisionIdTheTemplateSetsIsRefusedAsReadOnly() {
        JsonNode stamped = json("{\"EventBusArn\": \"" + BUS + "\", \"PolicyDocument\": {\"Statement\": []},"
                + " \"RevisionId\": \"x\"}");

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), stamped, standalone(null, null)));

        assertEquals("RevisionId is a ReadOnly property which cannot be specified in the template",
                refused.getMessage());
        verifyNoInteractions(service);
    }

    @Test
    void aPolicyDocumentWrittenAsAStringIsRefused() {
        JsonNode text = json("{\"EventBusArn\": \"" + BUS + "\", \"PolicyDocument\": \"{}\"}");

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), text, standalone(null, null)));

        assertEquals("Property [PolicyDocument] expected type: JSONObject, found: String", refused.getMessage());
        verifyNoInteractions(service);
    }

    @Test
    void anUpdateWritesANewRevisionEvenWhenTheStoredFormStaysTheSame() {
        busExists(BUS);
        when(service.getResourcePolicy(any(), eq(REGION))).thenReturn(new BusPolicy(BUS, "default", KEPT, "rev-1"));
        when(service.putResourcePolicy(any(), eq(REGION))).thenReturn(new BusPolicy(BUS, "default", KEPT, "rev-2"));
        StackResource resource = resource();

        provisioner.provision(resource, POLICY, standalone(BUS, POLICY));

        verify(service).putResourcePolicy(argThat(request -> request != null
                && "rev-1".equals(request.path("ExpectedRevisionId").asString())), eq(REGION));
        assertEquals("rev-2", resource.getAttributes().get("RevisionId"));
        assertTrue(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void anUpdateWithAnotherDocumentReplacesThePolicyAndARollbackPutsTheStoredOneBack() {
        busExists(BUS);
        when(service.getResourcePolicy(any(), eq(REGION))).thenReturn(new BusPolicy(BUS, "default", STORED, "rev-1"));
        when(service.putResourcePolicy(argThat(request -> request != null
                && "rev-1".equals(request.path("ExpectedRevisionId").asString())), eq(REGION)))
                .thenReturn(new BusPolicy(BUS, "default", KEPT, "rev-2"));
        when(service.putResourcePolicy(argThat(request -> request != null
                && STORED.equals(request.path("PolicyDocument").asString())), eq(REGION)))
                .thenReturn(new BusPolicy(BUS, "default", STORED, "rev-3"));
        StackResource resource = resource();

        provisioner.provision(resource, POLICY, standalone(BUS, POLICY));

        assertEquals("rev-2", resource.getAttributes().get("RevisionId"));
        assertFalse(provisioner.hasReplacementUpdate(resource), "the same bus updates in place");
        assertEquals(new UpdateCleanupResult(true, true, null, 0, null), provisioner.completeUpdate(resource));

        assertTrue(provisioner.rollbackUpdate(resource));

        assertEquals("rev-3", resource.getAttributes().get("RevisionId"));
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void anUpdateOfABusWithoutAPolicyCreatesItAndARollbackDeletesIt() {
        busExists(BUS);
        when(service.getResourcePolicy(any(), eq(REGION)))
                .thenThrow(new AwsException("ResourceNotFoundException", "none", 404));
        when(service.putResourcePolicy(any(), eq(REGION))).thenReturn(new BusPolicy(BUS, "default", KEPT, "rev-1"));
        StackResource resource = resource();

        provisioner.provision(resource, POLICY, standalone(BUS, POLICY));
        assertTrue(provisioner.rollbackUpdate(resource));

        verify(service).deleteResourcePolicy(argThat(request -> BUS.equals(request.path("ResourceArn").asString())),
                eq(REGION));
    }

    @Test
    void anUpdateToAnotherBusCreatesItsPolicyAndOwesTheOldOneADelete() {
        busExists(OTHER);
        when(service.putResourcePolicy(any(), eq(REGION)))
                .thenReturn(new BusPolicy(OTHER, "default", KEPT, "rev-9"));
        StackResource previous = resource();
        previous.setPhysicalId(BUS);

        StackResource resource = ProvisionContexts.provisionUpdate(provisioner, previous, props(OTHER),
                standalone(BUS, POLICY));

        assertEquals(OTHER, resource.getPhysicalId());
        assertTrue(provisioner.hasReplacementUpdate(resource));
        assertEquals(BUS, provisioner.updateCleanupPhysicalId(resource));
        verify(service, never()).getResourcePolicy(any(), anyString());
    }

    @Test
    void aDeleteTakesAMissingPolicyAsDeleted() {
        doThrow(new AwsException("ResourceNotFoundException", "gone", 404))
                .when(service).deleteResourcePolicy(any(), eq(REGION));

        provisioner.delete(TYPE, BUS, REGION);

        verify(service).deleteResourcePolicy(any(), eq(REGION));
    }

    @Test
    void aDeleteOfAStubFromBeforeThisProvisionerTouchesNothing() {
        provisioner.delete(TYPE, "Pol-0123abcd", REGION);

        verifyNoInteractions(service);
    }

    @Test
    void servesNothingWhileTheEventBridgeV2ServiceIsDisabled() {
        assertFalse(provisioner.serviceDisabled());

        when(service.isDisabled()).thenReturn(true);

        assertTrue(provisioner.serviceDisabled());
        assertEquals("floci.services.eventbridgev2.enabled", provisioner.serviceEnabledFlag());
    }

    private void busExists(String arn) {
        when(service.findEventBus(arn, REGION)).thenReturn(Optional.of(mock(EventBusV2.class)));
    }

    private static JsonNode props(String bus) {
        return json("{\"EventBusArn\": \"" + bus + "\", \"PolicyDocument\": {\"Version\": \"2012-10-17\","
                + " \"Statement\": [{\"Sid\": \"s1\"}]}}");
    }

    private static StackResource resource() {
        StackResource resource = new StackResource();
        resource.setLogicalId("Pol");
        resource.setResourceType(TYPE);
        return resource;
    }
}
