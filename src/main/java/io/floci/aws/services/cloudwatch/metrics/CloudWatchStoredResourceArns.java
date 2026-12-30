package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.cloudwatch.dashboards.CloudWatchDashboardsService;
import io.floci.aws.services.cloudwatch.metricstreams.CloudWatchMetricStreamsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks CloudWatch of the resources a request names: the tags it keeps on an alarm, a dashboard, a metric
 * stream or a Contributor Insights rule, which the request-resources table's resource-tag keys for those types take as
 * their values ({@code aws:ResourceTag/<key>}).
 */
@ApplicationScoped
public class CloudWatchStoredResourceArns implements StoredResourceArns {

    private final CloudWatchMetricsService metrics;
    private final CloudWatchDashboardsService dashboards;
    private final CloudWatchMetricStreamsService streams;
    private final InsightRuleService insightRules;
    private final RegionResolver regionResolver;

    @Inject
    public CloudWatchStoredResourceArns(CloudWatchMetricsService metrics, CloudWatchDashboardsService dashboards,
                                        CloudWatchMetricStreamsService streams, InsightRuleService insightRules,
                                        RegionResolver regionResolver) {
        this.metrics = metrics;
        this.dashboards = dashboards;
        this.streams = streams;
        this.insightRules = insightRules;
        this.regionResolver = regionResolver;
    }

    @Override
    public String namespace() {
        return "cloudwatch";
    }

    /** A request names each of them by the name its ARN ends in: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * {@inheritDoc}
     *
     * <p>The tags of the caller's alarm, dashboard, metric stream or rule the ARN names, as CloudWatch's tag operations
     * read them, each kind from the service that keeps it and as a copy taken under the monitor its tag changes hold; none
     * for an ARN of another account, whose resources CloudWatch keeps none of for the caller, or one naming no resource
     * it holds.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "cloudwatch")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.accountId().equals(regionResolver.getAccountId())) {
            return Map.of();
        }
        // Each kind by the resource part its ARN starts with, as the table's formats name it: a name may hold another
        // kind's word (an alarm named x:dashboard/y), which a match anywhere in the ARN would send to the wrong store.
        String resource = parsed.resource();
        try {
            Map<String, String> tags;
            if (resource.startsWith("alarm:") && !parsed.region().isBlank()) {
                tags = metrics.listTagsForResource(arn, parsed.region());
            } else if (resource.startsWith("dashboard/")) {
                tags = dashboards.listTagsForResource(arn, parsed.region());
            } else if (resource.startsWith("metric-stream/") && !parsed.region().isBlank()) {
                tags = streams.listTagsForResource(arn, parsed.region());
            } else if (InsightRuleService.isInsightRuleArn(arn) && !parsed.region().isBlank()) {
                tags = insightRules.listTagsForResource(arn, parsed.region());
            } else {
                return Map.of();
            }
            return StoredResourceArns.withEmptyValues(tags == null ? Map.of() : new LinkedHashMap<>(tags));
        } catch (AwsException expected) {
            // A resource CloudWatch does not hold has no stored tags for IAM to read.
            return Map.of();
        }
    }
}
