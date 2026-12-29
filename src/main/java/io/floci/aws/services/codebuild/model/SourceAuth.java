package io.floci.aws.services.codebuild.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** The credential of a project's own source, used in place of the account's source credentials. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SourceAuth(String type, String resource) {
}
