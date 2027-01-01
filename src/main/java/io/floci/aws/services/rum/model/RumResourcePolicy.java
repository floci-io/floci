package io.floci.aws.services.rum.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * The resource-based policy of an app monitor; the revision id is null until a request assigns one. The principal ids
 * are the unique id the policy keeps each role or user it names by, by the ARN it names it with, as IAM reads them when
 * the policy is saved, left out of a stored record when empty.
 */
@RegisterForReflection
public record RumResourcePolicy(String document, String revisionId,
                                @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> principalIds) {

    public RumResourcePolicy(String document, String revisionId) {
        this(document, revisionId, null);
    }
}
