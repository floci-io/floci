package io.floci.aws.services.ses.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A subscription topic within a SES V2 contact list. Mirrors the AWS {@code Topic}
 * shape: a topic name, its display name, the default subscription status
 * ({@code OPT_IN} or {@code OPT_OUT}), an optional description, and whether SES manages the
 * subscriptions to it ({@code ENABLED} or {@code DISABLED}).
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Topic {

    @JsonProperty("TopicName")
    private String topicName;

    @JsonProperty("DisplayName")
    private String displayName;

    @JsonProperty("DefaultSubscriptionStatus")
    private String defaultSubscriptionStatus;

    @JsonProperty("Description")
    private String description;

    @JsonProperty("SubscriptionManagement")
    private String subscriptionManagement;

    public Topic() {}

    public Topic(String topicName, String displayName, String defaultSubscriptionStatus,
                 String description) {
        this.topicName = topicName;
        this.displayName = displayName;
        this.defaultSubscriptionStatus = defaultSubscriptionStatus;
        this.description = description;
    }

    public String getTopicName() { return topicName; }
    public void setTopicName(String topicName) { this.topicName = topicName; }

    public String getDisplayName() { return displayName; }
    public void setDisplayName(String displayName) { this.displayName = displayName; }

    public String getDefaultSubscriptionStatus() { return defaultSubscriptionStatus; }
    public void setDefaultSubscriptionStatus(String defaultSubscriptionStatus) {
        this.defaultSubscriptionStatus = defaultSubscriptionStatus;
    }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    /** {@code null} when no value was given; {@link #effectiveSubscriptionManagement} applies the default. */
    public String getSubscriptionManagement() { return subscriptionManagement; }
    public void setSubscriptionManagement(String subscriptionManagement) {
        this.subscriptionManagement = subscriptionManagement;
    }

    public String effectiveSubscriptionManagement() {
        return subscriptionManagement == null ? "ENABLED" : subscriptionManagement;
    }

    @JsonIgnore
    public boolean isSubscriptionManaged() {
        return "ENABLED".equals(effectiveSubscriptionManagement());
    }
}
