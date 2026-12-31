package io.floci.aws.services.observabilityadmin;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.observabilityadmin.model.TelemetryEnrichment;
import io.floci.aws.services.resourceexplorer2.ResourceExplorer2Service;
import io.floci.aws.services.resourceexplorer2.model.IncludedProperty;
import io.floci.aws.services.resourceexplorer2.model.ManagedView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ObservabilityAdminServiceTest {
    private static final String REGION = "us-east-1";
    private static final String VIEW_ARN = "arn:aws:resource-explorer-2:us-east-1:000000000000:managed-view/"
            + ObservabilityAdminService.MANAGED_VIEW_NAME + "/11111111-2222-3333-4444-555555555555";

    private final ResourceExplorer2Service resourceExplorer = mock(ResourceExplorer2Service.class);
    private ObservabilityAdminService service;

    @BeforeEach
    void setUp() {
        when(resourceExplorer.createManagedView(REGION, ObservabilityAdminService.MANAGED_VIEW_NAME,
                ObservabilityAdminService.TRUSTED_SERVICE)).thenReturn(new ManagedView(VIEW_ARN,
                ObservabilityAdminService.MANAGED_VIEW_NAME, ObservabilityAdminService.TRUSTED_SERVICE,
                "000000000000", "arn:aws:iam::000000000000:root", List.of(new IncludedProperty("tags")),
                Instant.now()));
        service = new ObservabilityAdminService(AccountAwareStorageBackend.inMemory("000000000000"),
                resourceExplorer);
    }

    @Test
    void startRunsTheFeatureOnTheManagedViewResourceExplorerCreates() {
        TelemetryEnrichment started = service.startTelemetryEnrichment(REGION);

        assertTrue(started.running());
        assertEquals(VIEW_ARN, started.managedViewArn());
        assertEquals(started, service.getTelemetryEnrichmentStatus(REGION));
        assertTrue(service.telemetryEnrichmentRunning(REGION));
    }

    @Test
    void startIfStoppedStartsOnlyAFeatureThatIsNotRunning() {
        assertTrue(service.startTelemetryEnrichmentIfStopped(REGION));
        assertFalse(service.startTelemetryEnrichmentIfStopped(REGION));
        assertTrue(service.telemetryEnrichmentRunning(REGION));

        service.stopTelemetryEnrichment(REGION);
        assertTrue(service.startTelemetryEnrichmentIfStopped(REGION));
    }

    @Test
    void stopKeepsTheViewForTheNextStart() {
        service.startTelemetryEnrichment(REGION);

        TelemetryEnrichment stopped = service.stopTelemetryEnrichment(REGION);

        assertFalse(stopped.running());
        assertEquals(VIEW_ARN, stopped.managedViewArn());
        assertEquals(stopped, service.getTelemetryEnrichmentStatus(REGION));
        assertFalse(service.telemetryEnrichmentRunning(REGION));
    }

    @Test
    void aFeatureNeverStartedIsNotFoundAndStoppingItLeavesItSo() {
        AwsException notFound = assertThrows(AwsException.class, () -> service.getTelemetryEnrichmentStatus(REGION));
        assertEquals("ResourceNotFoundException", notFound.getErrorCode());
        assertEquals(404, notFound.getHttpStatus());

        TelemetryEnrichment stopped = service.stopTelemetryEnrichment(REGION);

        assertFalse(stopped.running());
        assertNull(stopped.managedViewArn());
        assertThrows(AwsException.class, () -> service.getTelemetryEnrichmentStatus(REGION));
        assertFalse(service.telemetryEnrichmentRunning(REGION));
        verify(resourceExplorer, never()).createManagedView(anyString(), anyString(), anyString());
    }

    @Test
    void eachRegionHasAFeatureOfItsOwn() {
        service.startTelemetryEnrichment(REGION);

        assertFalse(service.telemetryEnrichmentRunning("eu-west-1"));
        assertThrows(AwsException.class, () -> service.getTelemetryEnrichmentStatus("eu-west-1"));
    }
}
