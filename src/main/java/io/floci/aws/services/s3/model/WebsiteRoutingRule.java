package io.floci.aws.services.s3.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * One rule of a website configuration's {@code RoutingRules}. A rule without a {@code condition} applies to every
 * request.
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record WebsiteRoutingRule(Condition condition, Redirect redirect) {

    /** When both members are set, both have to hold. */
    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Condition(String keyPrefixEquals, String httpErrorCodeReturnedEquals) {}

    /** Members left out keep what the request had; at most one of the two key replacements is set. */
    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Redirect(String protocol, String hostName, String replaceKeyPrefixWith, String replaceKeyWith,
                           String httpRedirectCode) {}
}
