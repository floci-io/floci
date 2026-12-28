package io.floci.aws.services.accessanalyzer.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Analyzer {
    private String arn;
    private String name;
    private String type;
    private String status;
    private String createdAt;
    private Map<String, String> tags = new LinkedHashMap<>();
    private JsonNode configuration;
    private Map<String, ArchiveRule> archiveRules = Map.of();

    public Analyzer() {
    }

    public String getArn() {
        return arn;
    }

    public void setArn(String arn) {
        this.arn = arn;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(String createdAt) {
        this.createdAt = createdAt;
    }

    public Map<String, String> getTags() {
        return tags;
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags;
    }

    public JsonNode getConfiguration() {
        return configuration;
    }

    public void setConfiguration(JsonNode configuration) {
        this.configuration = configuration;
    }

    /** The analyzer's archive rules by name. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String, ArchiveRule> getArchiveRules() {
        return archiveRules;
    }

    public void setArchiveRules(Map<String, ArchiveRule> archiveRules) {
        this.archiveRules = archiveRules == null ? Map.of() : archiveRules;
    }
}
