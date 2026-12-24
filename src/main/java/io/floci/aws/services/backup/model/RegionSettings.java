package io.floci.aws.services.backup.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;
import java.util.TreeMap;

/** The AWS Backup settings of one account in one Region that the account has changed, as stored. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class RegionSettings {

    @JsonProperty("ResourceTypeOptInPreference")
    private Map<String, Boolean> resourceTypeOptInPreference = new TreeMap<>();

    @JsonProperty("ResourceTypeManagementPreference")
    private Map<String, Boolean> resourceTypeManagementPreference = new TreeMap<>();

    /** Null until the account sets one. */
    @JsonProperty("ResourceTypeOptInIncremental")
    private Map<String, Boolean> resourceTypeOptInIncremental;

    public Map<String, Boolean> getResourceTypeOptInIncremental() {
        return resourceTypeOptInIncremental;
    }

    public void setResourceTypeOptInIncremental(Map<String, Boolean> resourceTypeOptInIncremental) {
        this.resourceTypeOptInIncremental = resourceTypeOptInIncremental;
    }

    public Map<String, Boolean> getResourceTypeOptInPreference() {
        return resourceTypeOptInPreference;
    }

    public void setResourceTypeOptInPreference(Map<String, Boolean> resourceTypeOptInPreference) {
        this.resourceTypeOptInPreference = resourceTypeOptInPreference;
    }

    public Map<String, Boolean> getResourceTypeManagementPreference() {
        return resourceTypeManagementPreference;
    }

    public void setResourceTypeManagementPreference(Map<String, Boolean> resourceTypeManagementPreference) {
        this.resourceTypeManagementPreference = resourceTypeManagementPreference;
    }
}
