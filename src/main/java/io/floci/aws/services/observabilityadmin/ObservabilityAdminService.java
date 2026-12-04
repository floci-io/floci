package io.floci.aws.services.observabilityadmin;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Resettable;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.observabilityadmin.model.TelemetryEnrichment;
import io.floci.aws.services.resourceexplorer2.ResourceExplorer2Service;
import io.floci.aws.services.resourceexplorer2.model.ManagedView;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.util.Map;
import java.util.Optional;

/**
 * The resource tags for telemetry feature, one per account and Region. Starting it has Resource Explorer create "an
 * AWS index and managed view that indexes and discovers resources and tags in your account", as the CloudWatch user
 * guide's "Resource tags for telemetry" says; the feature then reads tags through that view. Floci changes state at
 * once, so the feature is never caught mid-transition and no request conflicts with one.
 */
@ApplicationScoped
public class ObservabilityAdminService implements Resettable {
    static final String STATUS_RUNNING = "Running";
    static final String STATUS_STOPPED = "Stopped";
    /**
     * The managed view's name. AWS documents the view but not its name, so this one is Floci's, in the form of the
     * one AWS managed view the Resource Explorer guide names, {@code AWSManagedViewForSSM}.
     */
    static final String MANAGED_VIEW_NAME = "AWSManagedViewForResourceTagsForTelemetry";
    /**
     * The service that creates and manages the view: the principal of the service-linked role whose policy,
     * {@code AWSObservabilityAdminTelemetryEnablementServiceRolePolicy}, grants
     * {@code resource-explorer-2:CreateManagedView} for this feature.
     */
    static final String TRUSTED_SERVICE = ServicePrincipals.of("telemetry-enablement.observabilityadmin");

    private final AccountAwareStorageBackend<TelemetryEnrichment> enrichments;
    private final ResourceExplorer2Service resourceExplorer;

    @Inject
    public ObservabilityAdminService(StorageFactory storageFactory, ResourceExplorer2Service resourceExplorer) {
        this(storageFactory.create("observabilityadmin", "observabilityadmin-telemetry-enrichment.json",
                new TypeReference<Map<String, TelemetryEnrichment>>() {}), resourceExplorer);
    }

    ObservabilityAdminService(AccountAwareStorageBackend<TelemetryEnrichment> enrichments,
                              ResourceExplorer2Service resourceExplorer) {
        this.enrichments = enrichments;
        this.resourceExplorer = resourceExplorer;
    }

    /** Starts the feature in {@code region} of the caller's account, creating its managed view the first time. */
    public synchronized TelemetryEnrichment startTelemetryEnrichment(String region) {
        ManagedView view = resourceExplorer.createManagedView(region, MANAGED_VIEW_NAME, TRUSTED_SERVICE);
        TelemetryEnrichment started = new TelemetryEnrichment(true, view.managedViewArn());
        enrichments.put(region, started);
        return started;
    }

    /**
     * Starts the feature in {@code region} as {@link #startTelemetryEnrichment} does while it is not running, and
     * answers false, changing nothing, while it runs. The check and the start hold one lock, so of two callers creating
     * the one feature at once only one gets it.
     */
    public synchronized boolean startTelemetryEnrichmentIfStopped(String region) {
        if (telemetryEnrichmentRunning(region)) {
            return false;
        }
        startTelemetryEnrichment(region);
        return true;
    }

    /**
     * Stops the feature in {@code region}. Stopping a feature that is stopped, or was never started, changes nothing:
     * the operation models no error for either, and a never-started feature still reads as never started.
     */
    public synchronized TelemetryEnrichment stopTelemetryEnrichment(String region) {
        Optional<TelemetryEnrichment> current = enrichments.get(region);
        if (current.isEmpty()) {
            return new TelemetryEnrichment(false, null);
        }
        TelemetryEnrichment stopped = new TelemetryEnrichment(false, current.get().managedViewArn());
        enrichments.put(region, stopped);
        return stopped;
    }

    /**
     * The feature in {@code region}. One never started answers {@code ResourceNotFoundException}, the operation's
     * modeled 404.
     */
    public TelemetryEnrichment getTelemetryEnrichmentStatus(String region) {
        return enrichments.get(region).orElseThrow(() -> new AwsException("ResourceNotFoundException",
                "The resource tags for telemetry feature has not been started in this account and Region.", 404));
    }

    /** Whether the feature runs in {@code region} of the caller's account. */
    public boolean telemetryEnrichmentRunning(String region) {
        return enrichments.get(region).map(TelemetryEnrichment::running).orElse(false);
    }

    /** Whether the feature runs in {@code region} of {@code accountId}, for a reader outside any request. */
    public boolean telemetryEnrichmentRunning(String accountId, String region) {
        return AccountAwareStorageBackend.getInAccount(enrichments, accountId, region)
                .map(TelemetryEnrichment::running).orElse(false);
    }

    @Override
    public void clear() {
        enrichments.clear();
    }
}
