package io.floci.aws.services.cloudwatch.metrics.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStreamFilter;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;

/**
 * The OTel enrichment running in one Region of an account: the filters and the tag enrichment setting its start or
 * last update stored. A stopped enrichment keeps nothing, because the next start is the one that stores them.
 *
 * <p>The selectors have the shape of a metric stream's filters, a namespace and optionally the metric names in it,
 * so they are kept as {@link MetricStreamFilter}.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record OTelEnrichment(List<MetricStreamFilter> includeFilters, List<MetricStreamFilter> excludeFilters,
                             boolean enableTagEnrichment, Instant createdAt, Instant updatedAt) {

    public OTelEnrichment {
        includeFilters = includeFilters == null ? List.of() : List.copyOf(includeFilters);
        excludeFilters = excludeFilters == null ? List.of() : List.copyOf(excludeFilters);
    }
}
