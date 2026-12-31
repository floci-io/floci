package com.floci.test;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.observabilityadmin.ObservabilityAdminClient;
import software.amazon.awssdk.services.observabilityadmin.model.GetTelemetryEnrichmentStatusResponse;
import software.amazon.awssdk.services.observabilityadmin.model.StartTelemetryEnrichmentResponse;
import software.amazon.awssdk.services.observabilityadmin.model.TelemetryEnrichmentStatus;
import software.amazon.awssdk.services.resourceexplorer2.ResourceExplorer2Client;
import software.amazon.awssdk.services.resourceexplorer2.model.ManagedView;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("CloudWatch Observability Admin")
class ObservabilityAdminTest {

    @Test
    @DisplayName("starts and stops resource tags for telemetry, with the Resource Explorer managed view it reads")
    void telemetryEnrichmentLifecycle() {
        try (ObservabilityAdminClient admin = TestFixtures.observabilityAdminClient();
             ResourceExplorer2Client explorer = TestFixtures.resourceExplorer2Client()) {
            StartTelemetryEnrichmentResponse started = admin.startTelemetryEnrichment(request -> { });
            try {
                assertThat(started.status()).isEqualTo(TelemetryEnrichmentStatus.RUNNING);
                String viewArn = started.awsResourceExplorerManagedViewArn();
                assertThat(viewArn).startsWith(TestFixtures.arn("resource-explorer-2", "000000000000",
                        "managed-view/"));

                GetTelemetryEnrichmentStatusResponse running = admin.getTelemetryEnrichmentStatus(request -> { });
                assertThat(running.status()).isEqualTo(TelemetryEnrichmentStatus.RUNNING);
                assertThat(running.awsResourceExplorerManagedViewArn()).isEqualTo(viewArn);

                ManagedView view = explorer.getManagedView(request -> request.managedViewArn(viewArn)).managedView();
                assertThat(view.managedViewArn()).isEqualTo(viewArn);
                assertThat(view.owner()).isEqualTo("000000000000");
            } finally {
                assertThat(admin.stopTelemetryEnrichment(request -> { }).status())
                        .isEqualTo(TelemetryEnrichmentStatus.STOPPED);
            }

            GetTelemetryEnrichmentStatusResponse stopped = admin.getTelemetryEnrichmentStatus(request -> { });
            assertThat(stopped.status()).isEqualTo(TelemetryEnrichmentStatus.STOPPED);
            assertThat(stopped.awsResourceExplorerManagedViewArn()).isNull();
        }
    }
}
