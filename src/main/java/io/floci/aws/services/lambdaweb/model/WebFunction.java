package io.floci.aws.services.lambdaweb.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** A Lambda Web Function with its revisions and endpoints. The function is the stored aggregate. */
@RegisterForReflection
public final class WebFunction {

    public String functionName;
    public String functionArn;
    public Instant createdAt;
    public Instant updatedAt;
    public Map<String, String> tags = new LinkedHashMap<>();
    public String policy;
    // The unique id the policy keeps each role or user it names by, by the ARN it names it with, as IAM reads them when
    // the policy is saved. Left out of a stored record when empty.
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String, String> policyPrincipalIds;
    public String policyRevisionId;
    public Map<String, WebFunctionRevision> revisions = new LinkedHashMap<>();
    public Map<String, WebFunctionEndpoint> endpoints = new LinkedHashMap<>();
}
