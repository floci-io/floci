package io.floci.aws.services.amplify.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** The CloudFormation stack of a branch's Amplify Gen 2 backend. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonIgnoreProperties(ignoreUnknown = true)
public record Backend(String stackArn) {
}
