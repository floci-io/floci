package io.floci.aws.services.cognito.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/**
 * Threat protection settings, stored on the user pool or app client they were set for. The settings AWS acts on
 * from a risk score, which Floci does not compute, are kept as the request gave them; the IP address ranges are
 * read at sign-in. A member the request left out is null.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record RiskConfiguration(Map<String, Object> compromisedCredentials, Map<String, Object> accountTakeover,
                                RiskExceptions exceptions, long lastModifiedDate) {

    /** The IP address ranges, in CIDR notation, that always block a sign-in or are never assessed. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RiskExceptions(List<String> blockedIpRanges, List<String> skippedIpRanges) {
    }
}
