package io.floci.aws.services.elasticbeanstalk.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
public class BeanstalkApplication {

    private String applicationName;
    private String applicationArn;
    private String description;
    private Instant dateCreated;
    private Instant dateUpdated;
    private final List<String> versions = new ArrayList<>();
    private final List<String> configurationTemplates = new ArrayList<>();
    /** Null for an application whose lifecycle was never set. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private ResourceLifecycle resourceLifecycle;
    private final Map<String, String> tags = new LinkedHashMap<>();

    public String getApplicationName() {
        return applicationName;
    }

    public void setApplicationName(String applicationName) {
        this.applicationName = applicationName;
    }

    public String getApplicationArn() {
        return applicationArn;
    }

    public void setApplicationArn(String applicationArn) {
        this.applicationArn = applicationArn;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public Instant getDateCreated() {
        return dateCreated;
    }

    public void setDateCreated(Instant dateCreated) {
        this.dateCreated = dateCreated;
    }

    public Instant getDateUpdated() {
        return dateUpdated;
    }

    public void setDateUpdated(Instant dateUpdated) {
        this.dateUpdated = dateUpdated;
    }

    public List<String> getVersions() {
        return versions;
    }

    public List<String> getConfigurationTemplates() {
        return configurationTemplates;
    }

    public ResourceLifecycle getResourceLifecycle() {
        return resourceLifecycle;
    }

    public void setResourceLifecycle(ResourceLifecycle resourceLifecycle) {
        this.resourceLifecycle = resourceLifecycle;
    }

    public Map<String, String> getTags() {
        return tags;
    }
}
