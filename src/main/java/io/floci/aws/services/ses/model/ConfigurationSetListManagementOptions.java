package io.floci.aws.services.ses.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** The contact list, and optionally the topic, a configuration set applies to the emails sent with it. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ConfigurationSetListManagementOptions {

    @JsonProperty("ContactListName")
    private String contactListName;

    @JsonProperty("TopicName")
    private String topicName;

    public ConfigurationSetListManagementOptions() {}

    public ConfigurationSetListManagementOptions(String contactListName, String topicName) {
        this.contactListName = contactListName;
        this.topicName = topicName;
    }

    public String getContactListName() { return contactListName; }
    public void setContactListName(String contactListName) { this.contactListName = contactListName; }

    public String getTopicName() { return topicName; }
    public void setTopicName(String topicName) { this.topicName = topicName; }
}
