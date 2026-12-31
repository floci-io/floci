package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.metrics.ResourceMetricsConfigurationService;
import io.floci.aws.services.cloudwatch.metrics.model.ResourceMetricsConfiguration;
import io.floci.aws.services.cloudwatch.metrics.model.ResourceMetricsConfiguration.ResourceMetricSelection;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The resource metrics configuration provisioner over a mocked configuration service, in us-east-1. */
class CloudWatchResourceMetricsConfigurationCfnProvisionerTest {
    private static final String REGION = "us-east-1";
    private static final String GROUP = "arn:aws:elasticache:us-east-1:000000000000:replicationgroup:orders";
    private static final String OTHER = "arn:aws:elasticache:us-east-1:000000000000:replicationgroup:billing";
    private static final String SNAPSHOT = CfnRollback.RESOURCE_METRICS_CONFIGURATION_UPDATE_SNAPSHOT_ATTR;
    private static final Instant CREATED = Instant.parse("2026-12-04T10:00:00.123456789Z");
    private static final JsonNode MEMORY = json("""
            {"ResourceArn": "%s", "MetricSelections": [{"IncludeMetrics": ["valkey.memory.used"]}]}""".formatted(GROUP));

    private final ResourceMetricsConfigurationService configurations = mock(ResourceMetricsConfigurationService.class);
    private final CloudWatchResourceMetricsConfigurationCfnProvisioner provisioner =
            new CloudWatchResourceMetricsConfigurationCfnProvisioner(configurations);

    @Test
    void aCreateConfiguresTheArnWithTheTemplatesSelections() {
        List<ResourceMetricSelection> memory = selections("valkey.memory.used");
        when(configurations.create(REGION, GROUP, memory)).thenReturn(configuration(GROUP, memory));
        StackResource resource = resource();

        provisioner.provision(resource, MEMORY, standalone(null, null));

        verify(configurations).create(REGION, GROUP, memory);
        assertEquals(GROUP, resource.getPhysicalId());
        assertEquals("2026-12-04T10:00:00.123Z", resource.getAttributes().get("CreatedAt"), "as the API answers it");
        assertEquals("2026-12-04T10:00:00.123Z", resource.getAttributes().get("UpdatedAt"));
    }

    @Test
    void aCreateWithoutSelectionsCollectsEveryDetailedMetric() {
        when(configurations.create(REGION, GROUP, null)).thenReturn(configuration(GROUP, null));

        provisioner.provision(resource(), json("{\"ResourceArn\": \"" + GROUP + "\"}"), standalone(null, null));

        verify(configurations).create(REGION, GROUP, null);
    }

    @Test
    void theSchemasListSizesFailModelValidationBeforeAnythingIsConfigured() {
        JsonNode twoSelections = json("""
                {"ResourceArn": "%s", "MetricSelections": [{"IncludeMetrics": ["valkey.memory.used"]},
                 {"IncludeMetrics": ["valkey.clients.connected"]}]}""".formatted(GROUP));
        JsonNode noMetrics = json("""
                {"ResourceArn": "%s", "MetricSelections": [{"IncludeMetrics": []}]}""".formatted(GROUP));

        AwsException tooMany = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), twoSelections, standalone(null, null)));
        AwsException tooFew = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), noMetrics, standalone(null, null)));

        assertEquals("InvalidRequest", tooMany.getErrorCode());
        assertEquals("Model validation failed (#/MetricSelections: expected maximum item count: 1, found: 2)",
                tooMany.getMessage());
        assertEquals("Model validation failed (#/MetricSelections/0/IncludeMetrics: expected minimum item count: 1, "
                + "found: 0)", tooFew.getMessage());
        verifyNoInteractions(configurations);
    }

    @Test
    void aCreateForAConfiguredArnFailsAsAlreadyExists() {
        when(configurations.create(anyString(), anyString(), any())).thenThrow(new AwsException("ConflictException",
                "This operation attempted to create a resource that already exists.", 409));

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), MEMORY, standalone(null, null)));

        assertEquals("AlreadyExists", refused.getErrorCode());
        assertEquals("Resource of type 'AWS::CloudWatch::ResourceMetricsConfiguration' with identifier '" + GROUP
                + "' already exists.", refused.getMessage());
    }

    @Test
    void anUpdateResolvingToTheStoredSelectionsWritesNothingAndHasNothingToUndo() {
        when(configurations.get(REGION, GROUP)).thenReturn(configuration(GROUP, selections("valkey.memory.used")));
        StackResource resource = resource();

        provisioner.provision(resource, MEMORY, standalone(GROUP, MEMORY));

        verify(configurations, never()).update(anyString(), anyString(), any());
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
        assertEquals(UpdateCleanupResult.notApplicable(), provisioner.completeUpdate(resource));
        assertTrue(provisioner.rollbackUpdate(resource));
        verify(configurations, never()).update(anyString(), anyString(), any());
    }

    /** What a selection's Ref to a replaced resource looks like here: the same template, other stored selections. */
    @Test
    void anUpdateResolvingToOtherSelectionsWritesThemAndARollbackPutsTheStoredOnesBack() {
        List<ResourceMetricSelection> hits = selections("valkey.keyspace.hits");
        List<ResourceMetricSelection> memory = selections("valkey.memory.used");
        when(configurations.get(REGION, GROUP)).thenReturn(configuration(GROUP, hits));
        when(configurations.update(REGION, GROUP, memory)).thenReturn(configuration(GROUP, memory));
        when(configurations.update(REGION, GROUP, hits)).thenReturn(new ResourceMetricsConfiguration(GROUP, hits,
                CREATED, Instant.parse("2026-12-04T11:00:00.456789Z")));
        StackResource resource = resource();

        provisioner.provision(resource, MEMORY, standalone(GROUP, MEMORY));

        verify(configurations).update(REGION, GROUP, memory);
        assertFalse(provisioner.hasReplacementUpdate(resource), "the same ARN updates in place");

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(configurations).update(REGION, GROUP, hits);
        assertEquals("2026-12-04T11:00:00.456Z", resource.getAttributes().get("UpdatedAt"),
                "the rollback's write is what GetResourceMetricsConfiguration answers");
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void aCommittedInPlaceUpdateSpendsItsSnapshot() {
        List<ResourceMetricSelection> memory = selections("valkey.memory.used");
        when(configurations.get(REGION, GROUP)).thenReturn(configuration(GROUP, selections("valkey.keyspace.hits")));
        when(configurations.update(REGION, GROUP, memory)).thenReturn(configuration(GROUP, memory));
        StackResource resource = resource();
        provisioner.provision(resource, MEMORY, standalone(GROUP, MEMORY));
        assertTrue(resource.getAttributes().containsKey(SNAPSHOT));

        assertEquals(new UpdateCleanupResult(true, true, null, 0, null), provisioner.completeUpdate(resource));
        provisioner.clearUpdate(resource);

        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
        assertEquals(UpdateCleanupResult.notApplicable(), provisioner.completeUpdate(resource));
    }

    @Test
    void aTimestampTheTemplateSetsIsRefusedAsReadOnly() {
        JsonNode stamped = json("{\"ResourceArn\": \"" + GROUP + "\", \"UpdatedAt\": \"2026-12-04T10:00:00Z\"}");

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), stamped, standalone(null, null)));

        assertEquals("InvalidRequest", refused.getErrorCode());
        assertEquals("UpdatedAt is a ReadOnly property which cannot be specified in the template",
                refused.getMessage());
        verifyNoInteractions(configurations);
    }

    @Test
    void anUpdateDroppingTheSelectionsClearsThem() {
        when(configurations.get(REGION, GROUP)).thenReturn(configuration(GROUP, selections("valkey.memory.used")));
        when(configurations.update(REGION, GROUP, null)).thenReturn(configuration(GROUP, null));

        provisioner.provision(resource(), json("{\"ResourceArn\": \"" + GROUP + "\"}"), standalone(GROUP, MEMORY));

        verify(configurations).update(REGION, GROUP, null);
    }

    @Test
    void anUpdateToAnotherArnCreatesItsConfigurationAndOwesTheOldOneADelete() {
        JsonNode other = json("{\"ResourceArn\": \"" + OTHER + "\"}");
        when(configurations.create(REGION, OTHER, null)).thenReturn(configuration(OTHER, null));
        StackResource previous = resource();
        previous.setPhysicalId(GROUP);

        StackResource resource = ProvisionContexts.provisionUpdate(provisioner, previous, other,
                standalone(GROUP, MEMORY));

        verify(configurations).create(REGION, OTHER, null);
        verify(configurations, never()).update(anyString(), anyString(), any());
        assertEquals(OTHER, resource.getPhysicalId());
        assertTrue(provisioner.hasReplacementUpdate(resource));
        assertEquals(GROUP, provisioner.updateCleanupPhysicalId(resource));
    }

    @Test
    void aDeleteTakesAMissingConfigurationAsDeleted() {
        doThrow(new AwsException("ResourceNotFoundException", "The named resource does not exist.", 404))
                .when(configurations).delete(REGION, GROUP);

        provisioner.delete("AWS::CloudWatch::ResourceMetricsConfiguration", GROUP, REGION);

        verify(configurations).delete(REGION, GROUP);
    }

    @Test
    void aDeleteOfAStubFromBeforeThisProvisionerTouchesNoConfiguration() {
        provisioner.delete("AWS::CloudWatch::ResourceMetricsConfiguration", "Config-0123abcd", REGION);

        verifyNoInteractions(configurations);
    }

    private static StackResource resource() {
        StackResource resource = new StackResource();
        resource.setLogicalId("Config");
        resource.setResourceType("AWS::CloudWatch::ResourceMetricsConfiguration");
        return resource;
    }

    private static List<ResourceMetricSelection> selections(String... metrics) {
        return List.of(new ResourceMetricSelection(List.of(metrics)));
    }

    private static ResourceMetricsConfiguration configuration(String arn, List<ResourceMetricSelection> selections) {
        return new ResourceMetricsConfiguration(arn, selections, CREATED, CREATED);
    }
}
