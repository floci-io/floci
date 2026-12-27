package io.floci.aws.services.ses.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The AWS SES V2 {@code MessageThreading} shape of a configuration set's tracking options. Every
 * member may be unset, {@code Status} included: UpdateConfigurationSet stores what it is given.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record MessageThreading(
        @JsonProperty("Status") String status,
        @JsonProperty("ReplyToLocalPartPrefix") String replyToLocalPartPrefix,
        @JsonProperty("ReplyToDisplayName") String replyToDisplayName,
        @JsonProperty("ReplyRuleSetArn") String replyRuleSetArn) {

    /** These options with every member {@code change} sets, an empty string included. */
    public MessageThreading mergedWith(MessageThreading change) {
        return new MessageThreading(
                change.status != null ? change.status : status,
                change.replyToLocalPartPrefix != null ? change.replyToLocalPartPrefix : replyToLocalPartPrefix,
                change.replyToDisplayName != null ? change.replyToDisplayName : replyToDisplayName,
                change.replyRuleSetArn != null ? change.replyRuleSetArn : replyRuleSetArn);
    }
}
