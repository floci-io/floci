package io.floci.aws.services.batch.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class BatchShareAttributes {
    private String shareIdentifier;
    private Double weightFactor;

    public BatchShareAttributes() {
    }

    public BatchShareAttributes(String shareIdentifier, Double weightFactor) {
        this.shareIdentifier = shareIdentifier;
        this.weightFactor = weightFactor;
    }

    public String getShareIdentifier() {
        return shareIdentifier;
    }

    public void setShareIdentifier(String shareIdentifier) {
        this.shareIdentifier = shareIdentifier;
    }

    public Double getWeightFactor() {
        return weightFactor;
    }

    public void setWeightFactor(Double weightFactor) {
        this.weightFactor = weightFactor;
    }
}
