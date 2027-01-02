package io.floci.aws.services.xray.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.Map;

/**
 * A resource policy of an account in a Region. {@code revision} counts its documents, from 1. The principal ids are the
 * unique id the policy keeps each role or user it names by, by the ARN it names it with, as IAM reads them when the
 * policy is saved, left out of a stored record when empty.
 */
@RegisterForReflection
public record XrayResourcePolicy(String name, String document, long revision, Instant lastUpdated,
                                 @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> principalIds) {

    public XrayResourcePolicy(String name, String document, long revision, Instant lastUpdated) {
        this(name, document, revision, lastUpdated, null);
    }
}
