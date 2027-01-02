package io.floci.aws.services.elasticache.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RegisterForReflection
public class ReplicationGroup {

    private String replicationGroupId;
    private String description;
    private ReplicationGroupStatus status;
    private AuthMode authMode;
    private Endpoint configurationEndpoint;
    private Instant createdAt;
    private int proxyPort;
    private String authToken; // stored plain-text for PASSWORD auth validation in the proxy
    /** The token before {@link #authToken}, which stays valid after a ROTATE until the next one or a SET. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String previousAuthToken;
    /**
     * Set once the auth mode stops telling: a group whose last user group was removed has no
     * access control but is still encrypted in transit. Null otherwise, see {@link #isEncryptedInTransit}.
     */
    private Boolean transitEncryptionEnabled;
    private String transitEncryptionMode;
    /** Users associated directly by user id, which Floci accepted before it modelled user groups. */
    private Set<String> associatedUserIds = new HashSet<>();
    private Set<String> userGroupIds = new LinkedHashSet<>();
    private String arn;
    private String region;
    private boolean atRestEncryptionEnabled;
    private String kmsKeyId;
    private int snapshotRetentionLimit;
    private String snapshotWindow;
    private Map<String, String> tags = new LinkedHashMap<>();
    private boolean clusterEnabled;
    private int numNodeGroups = 1;
    private int replicasPerNodeGroup;
    private int numCacheClusters = 1;
    /**
     * The numbers of a cluster-mode-disabled group's members, {@code <id>-001} upward, once a replica count
     * change has added or removed one. Empty until then, while the members are 1 to {@link #numCacheClusters}.
     */
    private List<Integer> memberNumbers = new ArrayList<>();
    /** The number of the member a cluster-mode-disabled group reports as primary; TestFailover moves it. */
    private int primaryMemberNumber = 1;
    private String engine;
    private String engineVersion;
    private String cacheNodeType;
    private String cacheParameterGroupName;
    private String cacheSubnetGroupName;
    private List<String> securityGroupIds = new ArrayList<>();
    private boolean automaticFailoverEnabled;
    private boolean multiAzEnabled;
    private List<ClusterNode> clusterNodes = new ArrayList<>();
    private List<LogDeliveryConfiguration> logDeliveryConfigurations = new ArrayList<>();

    // Transient fields — not persisted, restored on container restart
    private transient String containerId;
    private transient String containerHost;
    private transient int containerPort;

    public ReplicationGroup() {}

    public ReplicationGroup(String replicationGroupId, String description,
                            ReplicationGroupStatus status, AuthMode authMode,
                            Endpoint configurationEndpoint, Instant createdAt, int proxyPort) {
        this.replicationGroupId = replicationGroupId;
        this.description = description;
        this.status = status;
        this.authMode = authMode;
        this.configurationEndpoint = configurationEndpoint;
        this.createdAt = createdAt;
        this.proxyPort = proxyPort;
    }

    public String getReplicationGroupId() { return replicationGroupId; }
    public void setReplicationGroupId(String replicationGroupId) { this.replicationGroupId = replicationGroupId; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public ReplicationGroupStatus getStatus() { return status; }
    public void setStatus(ReplicationGroupStatus status) { this.status = status; }

    public AuthMode getAuthMode() { return authMode; }
    public void setAuthMode(AuthMode authMode) { this.authMode = authMode; }

    public Endpoint getConfigurationEndpoint() { return configurationEndpoint; }
    public void setConfigurationEndpoint(Endpoint configurationEndpoint) { this.configurationEndpoint = configurationEndpoint; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public int getProxyPort() { return proxyPort; }
    public void setProxyPort(int proxyPort) { this.proxyPort = proxyPort; }

    public String getAuthToken() { return authToken; }
    /** A group created with a blank token has none; earlier versions stored it as it was sent. */
    public void setAuthToken(String authToken) {
        this.authToken = authToken == null || authToken.isBlank() ? null : authToken;
    }

    public String getPreviousAuthToken() { return previousAuthToken; }
    public void setPreviousAuthToken(String previousAuthToken) { this.previousAuthToken = previousAuthToken; }

    /** Whether {@code token} is one of the group's AUTH tokens, of which a ROTATE leaves two. */
    public boolean takesAuthToken(String token) {
        return token != null && (token.equals(authToken) || token.equals(previousAuthToken));
    }

    /** Whether a ROTATE waits for its SET: the token before it is still taken, or none is asked for yet. */
    public boolean rotatesAuthToken() {
        return previousAuthToken != null || authToken != null && authMode != AuthMode.PASSWORD;
    }

    public String getTransitEncryptionMode() { return transitEncryptionMode; }
    public void setTransitEncryptionMode(String transitEncryptionMode) { this.transitEncryptionMode = transitEncryptionMode; }

    public Boolean getTransitEncryptionEnabled() { return transitEncryptionEnabled; }
    public void setTransitEncryptionEnabled(Boolean transitEncryptionEnabled) {
        this.transitEncryptionEnabled = transitEncryptionEnabled;
    }

    /** An auth token or IAM authentication implies encryption in transit, which Floci records as the auth mode. */
    @JsonIgnore
    public boolean isEncryptedInTransit() {
        return transitEncryptionEnabled != null ? transitEncryptionEnabled : authMode != AuthMode.NO_AUTH;
    }

    /** An encrypted group takes TLS only unless its mode is preferred, the mode clients migrate to TLS under. */
    public TransitEncryption transitEncryption() {
        if (!isEncryptedInTransit()) {
            return TransitEncryption.NONE;
        }
        return "preferred".equals(transitEncryptionMode) ? TransitEncryption.PREFERRED : TransitEncryption.REQUIRED;
    }

    public Set<String> getAssociatedUserIds() { return associatedUserIds; }
    public void setAssociatedUserIds(Set<String> associatedUserIds) {
        this.associatedUserIds = associatedUserIds != null ? associatedUserIds : new HashSet<>();
    }

    public Set<String> getUserGroupIds() { return userGroupIds; }
    public void setUserGroupIds(Set<String> userGroupIds) {
        this.userGroupIds = userGroupIds != null ? userGroupIds : new LinkedHashSet<>();
    }

    public String getContainerId() { return containerId; }
    public void setContainerId(String containerId) { this.containerId = containerId; }

    public String getContainerHost() { return containerHost; }
    public void setContainerHost(String containerHost) { this.containerHost = containerHost; }

    public int getContainerPort() { return containerPort; }
    public void setContainerPort(int containerPort) { this.containerPort = containerPort; }

    public boolean isAtRestEncryptionEnabled() { return atRestEncryptionEnabled; }
    public void setAtRestEncryptionEnabled(boolean atRestEncryptionEnabled) { this.atRestEncryptionEnabled = atRestEncryptionEnabled; }

    public String getKmsKeyId() { return kmsKeyId; }
    public void setKmsKeyId(String kmsKeyId) { this.kmsKeyId = kmsKeyId; }

    public int getSnapshotRetentionLimit() { return snapshotRetentionLimit; }
    public void setSnapshotRetentionLimit(int snapshotRetentionLimit) { this.snapshotRetentionLimit = snapshotRetentionLimit; }

    public String getSnapshotWindow() { return snapshotWindow; }
    public void setSnapshotWindow(String snapshotWindow) { this.snapshotWindow = snapshotWindow; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags == null ? new LinkedHashMap<>() : tags; }

    public String getArn() { return arn; }
    public void setArn(String arn) { this.arn = arn; }

    public String getRegion() { return region; }
    public void setRegion(String region) { this.region = region; }

    public boolean isClusterEnabled() { return clusterEnabled; }
    public void setClusterEnabled(boolean clusterEnabled) { this.clusterEnabled = clusterEnabled; }

    public int getNumNodeGroups() { return numNodeGroups; }
    public void setNumNodeGroups(int numNodeGroups) { this.numNodeGroups = numNodeGroups; }

    public int getReplicasPerNodeGroup() { return replicasPerNodeGroup; }
    public void setReplicasPerNodeGroup(int replicasPerNodeGroup) { this.replicasPerNodeGroup = replicasPerNodeGroup; }

    public int getNumCacheClusters() { return numCacheClusters; }
    public void setNumCacheClusters(int numCacheClusters) { this.numCacheClusters = numCacheClusters; }

    public List<Integer> getMemberNumbers() { return memberNumbers; }
    public void setMemberNumbers(List<Integer> memberNumbers) {
        this.memberNumbers = memberNumbers == null ? new ArrayList<>() : new ArrayList<>(memberNumbers);
    }

    public int getPrimaryMemberNumber() { return primaryMemberNumber; }
    public void setPrimaryMemberNumber(int primaryMemberNumber) { this.primaryMemberNumber = primaryMemberNumber; }

    public String getEngine() { return engine; }
    public void setEngine(String engine) { this.engine = engine; }

    public String getEngineVersion() { return engineVersion; }
    public void setEngineVersion(String engineVersion) { this.engineVersion = engineVersion; }

    public String getCacheNodeType() { return cacheNodeType; }
    public void setCacheNodeType(String cacheNodeType) { this.cacheNodeType = cacheNodeType; }

    public String getCacheParameterGroupName() { return cacheParameterGroupName; }
    public void setCacheParameterGroupName(String cacheParameterGroupName) { this.cacheParameterGroupName = cacheParameterGroupName; }

    public String getCacheSubnetGroupName() { return cacheSubnetGroupName; }
    public void setCacheSubnetGroupName(String cacheSubnetGroupName) { this.cacheSubnetGroupName = cacheSubnetGroupName; }

    public boolean isAutomaticFailoverEnabled() { return automaticFailoverEnabled; }
    public void setAutomaticFailoverEnabled(boolean automaticFailoverEnabled) { this.automaticFailoverEnabled = automaticFailoverEnabled; }

    public boolean isMultiAzEnabled() { return multiAzEnabled; }
    public void setMultiAzEnabled(boolean multiAzEnabled) { this.multiAzEnabled = multiAzEnabled; }

    public List<ClusterNode> getClusterNodes() { return clusterNodes; }
    public void setClusterNodes(List<ClusterNode> clusterNodes) {
        this.clusterNodes = clusterNodes != null ? clusterNodes : new ArrayList<>();
    }

    public List<LogDeliveryConfiguration> getLogDeliveryConfigurations() { return logDeliveryConfigurations; }
    public void setLogDeliveryConfigurations(List<LogDeliveryConfiguration> logDeliveryConfigurations) {
        this.logDeliveryConfigurations = logDeliveryConfigurations == null
                ? new ArrayList<>() : new ArrayList<>(logDeliveryConfigurations);
    }

    public List<String> getSecurityGroupIds() { return securityGroupIds; }
    public void setSecurityGroupIds(List<String> securityGroupIds) {
        this.securityGroupIds = securityGroupIds == null ? new ArrayList<>() : new ArrayList<>(securityGroupIds);
    }
}
