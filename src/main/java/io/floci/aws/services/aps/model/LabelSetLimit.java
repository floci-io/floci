package io.floci.aws.services.aps.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * One of a workspace's label sets and the most active series that may match it; an empty label set is the default
 * bucket, which counts the series no other set matches. A null {@code maxSeries} sets no limit.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class LabelSetLimit {

    private Map<String, String> labelSet;
    private Long maxSeries;

    public LabelSetLimit() {
    }

    public LabelSetLimit(Map<String, String> labelSet, Long maxSeries) {
        setLabelSet(labelSet);
        this.maxSeries = maxSeries;
    }

    public Map<String, String> getLabelSet() { return labelSet; }
    public void setLabelSet(Map<String, String> labelSet) {
        this.labelSet = labelSet != null ? Map.copyOf(labelSet) : Map.of();
    }

    public Long getMaxSeries() { return maxSeries; }
    public void setMaxSeries(Long maxSeries) { this.maxSeries = maxSeries; }
}
