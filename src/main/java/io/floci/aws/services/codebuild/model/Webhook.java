package io.floci.aws.services.codebuild.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/** A project's webhook as {@code BatchGetProjects} returns it, without its secret. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Webhook(String payloadUrl, String branchFilter, List<List<Filter>> filterGroups, String buildType,
                      Boolean manualCreation, Double lastModifiedSecret, ScopeConfiguration scopeConfiguration,
                      String status, PullRequestBuildPolicy pullRequestBuildPolicy) {

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Filter(String type, String pattern, Boolean excludeMatchedPattern) {
    }

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ScopeConfiguration(String name, String domain, String scope) {
    }

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PullRequestBuildPolicy(String requiresCommentApproval, List<String> approverRoles) {
    }

    /** This webhook, as a request asked for it, once created. */
    public Webhook created(String payloadUrl, Double lastModifiedSecret) {
        return new Webhook(payloadUrl, branchFilter, filterGroups, buildType, manualCreation, lastModifiedSecret,
                scopeConfiguration, "ACTIVE", pullRequestBuildPolicy);
    }

    /** This webhook with the members {@code changes} gives; an update changes neither its scope nor its URL. */
    public Webhook updated(Webhook changes, Double lastModifiedSecret) {
        return new Webhook(payloadUrl,
                changes.branchFilter() != null ? changes.branchFilter() : branchFilter,
                changes.filterGroups() != null ? changes.filterGroups() : filterGroups,
                changes.buildType() != null ? changes.buildType() : buildType,
                manualCreation, lastModifiedSecret, scopeConfiguration, status,
                changes.pullRequestBuildPolicy() != null ? changes.pullRequestBuildPolicy() : pullRequestBuildPolicy);
    }
}
