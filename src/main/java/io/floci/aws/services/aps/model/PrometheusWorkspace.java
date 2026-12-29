package io.floci.aws.services.aps.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class PrometheusWorkspace {

    private String workspaceId;
    private String alias;
    private String arn;
    // WorkspaceStatusCode: the emulator only ever stores ACTIVE (creation is instantaneous).
    private String status;
    private String prometheusEndpoint;
    private Instant createdAt;
    private String kmsKeyArn;
    private List<String> kmsGrantIds;
    private volatile Map<String, String> tags = new ConcurrentHashMap<>();
    private String aliasClientToken;

    public PrometheusWorkspace() {
    }

    public String getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }

    public String getAlias() { return alias; }
    public void setAlias(String alias) { this.alias = alias; }

    public String getArn() { return arn; }
    public void setArn(String arn) { this.arn = arn; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getPrometheusEndpoint() { return prometheusEndpoint; }
    public void setPrometheusEndpoint(String prometheusEndpoint) { this.prometheusEndpoint = prometheusEndpoint; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    /** The clientToken of the alias update that last changed the alias, null for none. */
    public String getAliasClientToken() { return aliasClientToken; }
    public void setAliasClientToken(String aliasClientToken) { this.aliasClientToken = aliasClientToken; }

    public String getKmsKeyArn() { return kmsKeyArn; }
    public void setKmsKeyArn(String kmsKeyArn) { this.kmsKeyArn = kmsKeyArn; }

    /**
     * The grants AMP made on {@link #getKmsKeyArn() the key} for the workspace, by id; null for a workspace stored
     * before Floci kept them.
     */
    public List<String> getKmsGrantIds() { return kmsGrantIds; }
    public void setKmsGrantIds(List<String> kmsGrantIds) {
        this.kmsGrantIds = kmsGrantIds != null ? List.copyOf(kmsGrantIds) : null;
    }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) {
        this.tags = tags != null ? new ConcurrentHashMap<>(tags) : new ConcurrentHashMap<>();
    }
}
