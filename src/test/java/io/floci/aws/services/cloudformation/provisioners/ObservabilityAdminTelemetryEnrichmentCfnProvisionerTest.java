package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.observabilityadmin.ObservabilityAdminService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The resource tags for telemetry provisioner over a mocked ObservabilityAdmin service, in us-east-1. */
class ObservabilityAdminTelemetryEnrichmentCfnProvisionerTest {
    private static final String REGION = "us-east-1";
    private static final JsonNode ACCOUNT_SCOPE = json("{\"Scope\": \"ACCOUNT\"}");

    private final ObservabilityAdminService observabilityAdmin = mock(ObservabilityAdminService.class);
    private final ObservabilityAdminTelemetryEnrichmentCfnProvisioner provisioner =
            new ObservabilityAdminTelemetryEnrichmentCfnProvisioner(observabilityAdmin);

    @Test
    void aCreateStartsTheFeature() {
        when(observabilityAdmin.startTelemetryEnrichmentIfStopped(REGION)).thenReturn(true);
        when(observabilityAdmin.telemetryEnrichmentRunning(REGION)).thenReturn(true);
        StackResource resource = resource();

        provisioner.provision(resource, ACCOUNT_SCOPE, standalone(null, null));

        verify(observabilityAdmin).startTelemetryEnrichmentIfStopped(REGION);
        assertEquals("ACCOUNT", resource.getPhysicalId());
        assertEquals("RUNNING", resource.getAttributes().get("Status"));
    }

    @Test
    void aCreateWhileTheFeatureRunsFailsAsAlreadyExists() {
        when(observabilityAdmin.startTelemetryEnrichmentIfStopped(REGION)).thenReturn(false);

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), ACCOUNT_SCOPE, standalone(null, null)));

        assertEquals("AlreadyExists", refused.getErrorCode());
        assertEquals("Resource of type 'AWS::ObservabilityAdmin::TelemetryEnrichment' with identifier 'ACCOUNT'"
                + " already exists.", refused.getMessage());
    }

    @Test
    void anUpdateKeepingTheScopeStartsNothing() {
        when(observabilityAdmin.telemetryEnrichmentRunning(REGION)).thenReturn(true);
        StackResource resource = resource();

        provisioner.provision(resource, ACCOUNT_SCOPE, standalone("ACCOUNT", ACCOUNT_SCOPE));

        verify(observabilityAdmin, never()).startTelemetryEnrichmentIfStopped(anyString());
        assertEquals("RUNNING", resource.getAttributes().get("Status"));
        assertTrue(provisioner.rollbackUpdate(resource));
    }

    @Test
    void aScopeOtherThanAccountFailsModelValidation() {
        AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(resource(),
                json("{\"Scope\": \"ORGANIZATION\"}"), standalone(null, null)));

        assertTrue(refused.getMessage().contains("#/Scope: failed validation constraint for keyword [enum])"),
                refused.getMessage());
        verify(observabilityAdmin, never()).startTelemetryEnrichmentIfStopped(anyString());
    }

    @Test
    void aDeleteStopsTheFeatureInItsRegion() {
        provisioner.delete("AWS::ObservabilityAdmin::TelemetryEnrichment", "ACCOUNT", "eu-west-1");

        verify(observabilityAdmin).stopTelemetryEnrichment("eu-west-1");
    }

    private static StackResource resource() {
        StackResource resource = new StackResource();
        resource.setLogicalId("Tags");
        resource.setResourceType("AWS::ObservabilityAdmin::TelemetryEnrichment");
        return resource;
    }
}
