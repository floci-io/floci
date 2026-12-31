package io.floci.aws.services.redshift.metrics;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.MinuteMetricsPublisher;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.VendedResource;
import io.floci.aws.services.redshift.RedshiftService;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Supplies available clusters and collector samples to the shared minute publisher. */
@ApplicationScoped
public class RedshiftMetricsPublisher {

    static final String NAMESPACE = "AWS/Redshift";
    /** A cluster, as the user guide's "Supported resources and metrics" page for OTel enrichment names it. */
    static final String RESOURCE_TYPE = "AWS::Redshift::Cluster";

    private final MinuteMetricsPublisher<RedshiftMetricTarget> publisher;

    @Inject
    public RedshiftMetricsPublisher(RedshiftService redshiftService, CloudWatchMetricsService metricsService,
                                    Instance<RedshiftMetricCollector> collectors, EmulatorConfig config) {
        this(redshiftService, metricsService, collectors, isEnabled(config),
                config.services().cloudwatchmetrics().maxStoredDatapoints());
    }

    RedshiftMetricsPublisher(RedshiftService redshiftService, CloudWatchMetricsService metricsService,
                             Iterable<RedshiftMetricCollector> collectors, boolean enabled,
                             int maxStoredDatapoints) {
        this.publisher = new MinuteMetricsPublisher<>(metricsService, NAMESPACE, enabled, maxStoredDatapoints) {
            @Override
            protected List<RedshiftMetricTarget> collectTargets(Instant now) {
                return redshiftService.availableMetricTargets();
            }

            @Override
            protected List<MetricDatum> collectDatums(RedshiftMetricTarget target, long timestampSeconds) {
                List<MetricDatum> datums = new ArrayList<>();
                for (RedshiftMetricCollector collector : collectors) {
                    datums.addAll(collector.collect(target, timestampSeconds));
                }
                return datums;
            }

            @Override
            protected String accountId(RedshiftMetricTarget target) {
                return target.accountId();
            }

            @Override
            protected String region(RedshiftMetricTarget target) {
                return target.region();
            }

            @Override
            protected String targetName(RedshiftMetricTarget target) {
                return target.cluster().getClusterIdentifier();
            }

            @Override
            protected VendedResource resource(RedshiftMetricTarget target) {
                return new VendedResource(RESOURCE_TYPE, target.clusterArn(), target.cluster().getTags());
            }
        };
    }

    static boolean isEnabled(EmulatorConfig config) {
        return config.services().redshift().enabled() && config.services().redshift().cloudwatchMetricsEnabled()
                && config.services().cloudwatchmetrics().enabled();
    }

    void onStart(@Observes StartupEvent ignored) {
        publisher.start();
    }

    void onStop(@Observes @Priority(1000) ShutdownEvent ignored) {
        publisher.stop();
    }

    void publish(Instant now) {
        publisher.publish(now);
    }

}
