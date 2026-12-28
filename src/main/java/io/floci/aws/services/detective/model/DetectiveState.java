package io.floci.aws.services.detective.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class DetectiveState {
    private String adminAccountId;
    private boolean graph;
    /** The last part of the graph's ARN; null in a state stored before graphs had one of their own. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String graphId;
    /** When the graph was created; null in a state stored before it was recorded. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Instant createdTime;
    private boolean autoEnable;
    private Map<String, DetectiveMember> members = new LinkedHashMap<>();
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> tags = new LinkedHashMap<>();

    public DetectiveState() {
    }

    public String getAdminAccountId() { return adminAccountId; }
    public void setAdminAccountId(String adminAccountId) { this.adminAccountId = adminAccountId; }
    public boolean isGraph() { return graph; }
    public void setGraph(boolean graph) { this.graph = graph; }
    public String getGraphId() { return graphId; }
    public void setGraphId(String graphId) { this.graphId = graphId; }
    public Instant getCreatedTime() { return createdTime; }
    public void setCreatedTime(Instant createdTime) { this.createdTime = createdTime; }
    public boolean isAutoEnable() { return autoEnable; }
    public void setAutoEnable(boolean autoEnable) { this.autoEnable = autoEnable; }
    public Map<String, DetectiveMember> getMembers() { return members; }
    public void setMembers(Map<String, DetectiveMember> members) { this.members = members; }
    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags; }
}
