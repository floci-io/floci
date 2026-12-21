package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.metrics.OTelEnrichmentService;
import io.floci.aws.services.cloudwatch.metrics.model.OTelEnrichment;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStreamFilter;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The OTel enrichment provisioner over a mocked enrichment service, in us-east-1 of account 000000000000. */
class CloudWatchOTelEnrichmentCfnProvisionerTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String SNAPSHOT = CfnRollback.OTEL_ENRICHMENT_UPDATE_SNAPSHOT_ATTR;
    private static final JsonNode SQS = json("""
            {"IncludeFilters": [{"Namespace": "AWS/SQS", "MetricNames": ["NumberOfMessagesSent"]}]}""");

    private final OTelEnrichmentService enrichments = mock(OTelEnrichmentService.class);
    private final CloudWatchOTelEnrichmentCfnProvisioner provisioner =
            new CloudWatchOTelEnrichmentCfnProvisioner(enrichments);

    @Test
    void aCreateStartsEnrichmentWithTheTemplatesFilters() {
        when(enrichments.startIfStopped(eq(REGION), any(), any(), isNull()))
                .thenReturn(Optional.of(enrichment(List.of())));
        StackResource resource = resource();

        provisioner.provision(resource, SQS, standalone(null, null));

        ArgumentCaptor<List<MetricStreamFilter>> include = filters();
        ArgumentCaptor<List<MetricStreamFilter>> exclude = filters();
        verify(enrichments).startIfStopped(eq(REGION), include.capture(), exclude.capture(), isNull());
        assertEquals(List.of("AWS/SQS[NumberOfMessagesSent]"), render(include.getValue()));
        assertEquals(List.of(), render(exclude.getValue()));
        assertEquals(ACCOUNT, resource.getPhysicalId());
        assertEquals(ACCOUNT, resource.getAttributes().get("AccountId"));
        assertEquals("RUNNING", resource.getAttributes().get("Status"));
    }

    @Test
    void aCreateWhileEnrichmentRunsFailsAsAlreadyExists() {
        when(enrichments.startIfStopped(anyString(), any(), any(), any())).thenReturn(Optional.empty());

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), SQS, standalone(null, null)));

        assertEquals("AlreadyExists", refused.getErrorCode());
        assertEquals("Resource of type 'AWS::CloudWatch::OTelEnrichment' with identifier '" + ACCOUNT
                + "' already exists.", refused.getMessage());
    }

    @Test
    void anUpdateResolvingToTheRunningFiltersWritesNothingAndHasNothingToUndo() {
        when(enrichments.get(REGION)).thenReturn(Optional.of(enrichment(List.of(
                new MetricStreamFilter("AWS/SQS", List.of("NumberOfMessagesSent"))))));
        StackResource resource = resource();

        provisioner.provision(resource, SQS, standalone(ACCOUNT, SQS));

        verify(enrichments, never()).update(anyString(), any(), any(), any());
        assertTrue(provisioner.rollbackUpdate(resource));
        verify(enrichments, never()).update(anyString(), any(), any(), any());
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
    }

    /** What a filter's Ref to a replaced resource looks like here: the same template, other running filters. */
    @Test
    void anUpdateResolvingToOtherFiltersWritesThemAndARollbackPutsTheRunningOnesBack() {
        when(enrichments.get(REGION)).thenReturn(Optional.of(enrichment(List.of(
                new MetricStreamFilter("AWS/Lambda", List.of())))));
        StackResource resource = resource();

        provisioner.provision(resource, SQS, standalone(ACCOUNT, SQS));

        ArgumentCaptor<List<MetricStreamFilter>> written = filters();
        verify(enrichments).update(eq(REGION), written.capture(), any(), isNull());
        assertEquals(List.of("AWS/SQS[NumberOfMessagesSent]"), render(written.getValue()));
        assertTrue(provisioner.retainsFailedUpdateState(resource));
        assertEquals(new UpdateCleanupResult(true, true, null, 0, null), provisioner.completeUpdate(resource));

        assertTrue(provisioner.rollbackUpdate(resource));

        ArgumentCaptor<List<MetricStreamFilter>> restored = filters();
        verify(enrichments).restore(eq(REGION), restored.capture(), eq(List.of()));
        assertEquals(List.of("AWS/Lambda[]"), render(restored.getValue()));
        verify(enrichments).update(eq(REGION), any(), any(), isNull());
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
        assertEquals(UpdateCleanupResult.notApplicable(), provisioner.completeUpdate(resource));
    }

    /**
     * A rollback puts back the filters the running enrichment held, even ones a rule added since would refuse, so the
     * stack does not end up failing to roll back.
     */
    @Test
    void aRollbackRestoresFiltersARuleAddedSinceWouldRefuse() {
        when(enrichments.get(REGION)).thenReturn(Optional.of(enrichment(List.of(
                new MetricStreamFilter("AWS/Lambda", List.of("Errors")),
                new MetricStreamFilter("AWS/Lambda", List.of("Throttles"))))));
        StackResource resource = resource();
        provisioner.provision(resource, SQS, standalone(ACCOUNT, SQS));

        assertTrue(provisioner.rollbackUpdate(resource));

        ArgumentCaptor<List<MetricStreamFilter>> restored = filters();
        verify(enrichments).restore(eq(REGION), restored.capture(), eq(List.of()));
        assertEquals(List.of("AWS/Lambda[Errors]", "AWS/Lambda[Throttles]"), render(restored.getValue()));
    }

    @Test
    void anUpdateDroppingAListClearsIt() {
        JsonNode both = json("""
                {"IncludeFilters": [{"Namespace": "AWS/SQS", "MetricNames": ["NumberOfMessagesSent"]}],
                 "ExcludeFilters": [{"Namespace": "AWS/EC2"}]}""");
        when(enrichments.get(REGION)).thenReturn(Optional.of(new OTelEnrichment(
                List.of(new MetricStreamFilter("AWS/SQS", List.of("NumberOfMessagesSent"))),
                List.of(new MetricStreamFilter("AWS/EC2", List.of())), true, Instant.EPOCH, Instant.EPOCH)));

        provisioner.provision(resource(), SQS, standalone(ACCOUNT, both));

        verify(enrichments).update(eq(REGION), any(), eq(List.of()), isNull());
    }

    @Test
    void anUpdateWhileTheLastOnesCleanupIsPendingIsRefused() {
        StackResource resource = resource();
        resource.getAttributes().put(SNAPSHOT, "{}");

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource, SQS, standalone(ACCOUNT, SQS)));

        assertEquals("ResourceConflictException", refused.getErrorCode());
        verify(enrichments, never()).update(anyString(), any(), any(), any());
    }

    @Test
    void aSelectorGivenTwiceFailsModelValidation() {
        JsonNode twice = json("""
                {"IncludeFilters": [{"Namespace": "AWS/SQS"}, {"Namespace": "AWS/SQS"}]}""");

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), twice, standalone(null, null)));

        assertTrue(refused.getMessage().contains("#/IncludeFilters: array items are not unique)"),
                refused.getMessage());
        verify(enrichments, never()).startIfStopped(anyString(), any(), any(), any());
    }

    @Test
    void aMetricNameGivenTwiceAndMoreThanAHundredSelectorsFailModelValidation() {
        JsonNode nameTwice = json("""
                {"ExcludeFilters": [{"Namespace": "AWS/SQS", "MetricNames": ["NumberOfMessagesSent",
                 "NumberOfMessagesSent"]}]}""");
        StringBuilder selectors = new StringBuilder();
        for (int i = 0; i < 101; i++) {
            selectors.append(i == 0 ? "" : ",").append("{\"Namespace\": \"Namespace").append(i).append("\"}");
        }
        JsonNode tooMany = json("{\"IncludeFilters\": [" + selectors + "]}");

        assertEquals("Model validation failed (#/ExcludeFilters/0/MetricNames: array items are not unique)",
                assertThrows(AwsException.class,
                        () -> provisioner.provision(resource(), nameTwice, standalone(null, null))).getMessage());
        assertEquals("Model validation failed (#/IncludeFilters: expected maximum item count: 100, found: 101)",
                assertThrows(AwsException.class,
                        () -> provisioner.provision(resource(), tooMany, standalone(null, null))).getMessage());
        verify(enrichments, never()).startIfStopped(anyString(), any(), any(), any());
    }

    @Test
    void aDeleteStopsEnrichmentInItsRegion() {
        provisioner.delete("AWS::CloudWatch::OTelEnrichment", ACCOUNT, "eu-west-1");

        verify(enrichments).stop("eu-west-1");
    }

    private static StackResource resource() {
        StackResource resource = new StackResource();
        resource.setLogicalId("Enrichment");
        resource.setResourceType("AWS::CloudWatch::OTelEnrichment");
        return resource;
    }

    private static OTelEnrichment enrichment(List<MetricStreamFilter> include) {
        return new OTelEnrichment(include, List.of(), true, Instant.EPOCH, Instant.EPOCH);
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<List<MetricStreamFilter>> filters() {
        return ArgumentCaptor.forClass(List.class);
    }

    /** Each selector as its namespace and metric names, the filter type having no equality of its own. */
    private static List<String> render(List<MetricStreamFilter> filters) {
        return filters.stream().map(filter -> filter.getNamespace() + filter.getMetricNames()).toList();
    }
}
