package io.floci.aws.services.servicequotas.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** A quota increase a template requests in one Region of a new account. */
@RegisterForReflection
public record QuotaTemplateRequest(String awsRegion, String serviceCode, String quotaCode, double desiredValue) {

    public boolean isFor(String region, String service, String quota) {
        return awsRegion.equals(region) && serviceCode.equals(service) && quotaCode.equals(quota);
    }
}
