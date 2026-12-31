package io.floci.aws.services.ses.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * The AWS SES V2 {@code ContactListOptions} union of a configuration set: exactly one of
 * {@code NoContactListOptions} (an empty structure) or {@code ListManagementOptions} is set once
 * {@code SesContactService} has accepted it.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ContactListOptions {

    @JsonProperty("NoContactListOptions")
    private Map<String, String> noContactListOptions;

    @JsonProperty("ListManagementOptions")
    private ConfigurationSetListManagementOptions listManagementOptions;

    public ContactListOptions() {}

    public ContactListOptions(boolean noContactList, ConfigurationSetListManagementOptions listManagementOptions) {
        this.noContactListOptions = noContactList ? Map.of() : null;
        this.listManagementOptions = listManagementOptions;
    }

    public Map<String, String> getNoContactListOptions() { return noContactListOptions; }
    public void setNoContactListOptions(Map<String, String> noContactListOptions) {
        this.noContactListOptions = noContactListOptions;
    }

    public ConfigurationSetListManagementOptions getListManagementOptions() { return listManagementOptions; }
    public void setListManagementOptions(ConfigurationSetListManagementOptions listManagementOptions) {
        this.listManagementOptions = listManagementOptions;
    }
}
