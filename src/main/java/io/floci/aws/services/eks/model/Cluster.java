package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Cluster {

    @JsonProperty("name")
    private String name;

    @JsonProperty("arn")
    private String arn;

    @JsonProperty("clientRequestToken")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String clientRequestToken;

    @JsonProperty("createRequest")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private JsonNode createRequest;

    @JsonProperty("createdAt")
    @JsonFormat(shape = JsonFormat.Shape.NUMBER)
    private Instant createdAt;

    @JsonProperty("version")
    private String version;

    @JsonProperty("endpoint")
    private String endpoint;

    @JsonProperty("roleArn")
    private String roleArn;

    @JsonProperty("resourcesVpcConfig")
    private ResourcesVpcConfig resourcesVpcConfig;

    @JsonProperty("kubernetesNetworkConfig")
    private KubernetesNetworkConfig kubernetesNetworkConfig;

    @JsonProperty("logging")
    private Logging logging;

    @JsonProperty("encryptionConfig")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<EncryptionConfig> encryptionConfig;

    @JsonProperty("status")
    private ClusterStatus status;

    @JsonProperty("certificateAuthority")
    private CertificateAuthority certificateAuthority;

    @JsonProperty("identity")
    private ClusterIdentity identity;

    @JsonProperty("platformVersion")
    private String platformVersion;

    @JsonProperty("tags")
    private volatile Map<String, String> tags;

    @JsonIgnore
    private String containerId;

    @JsonIgnore
    private String accountId;

    @JsonIgnore
    private String internalEndpoint;

    @JsonIgnore
    private int hostPort;

    @JsonIgnore
    private String podCidr;

    /**
     * In-memory marker that the k3s container was replaced while the cluster stayed ACTIVE, as a
     * first node group changing the node's capacity does, so the readiness poller still has to
     * verify the new API server and finalize the cluster against it.
     */
    @JsonIgnore
    private boolean finalizePending;

    /**
     * Internal flag indicating whether the Kubernetes version was explicitly requested by
     * the caller (true) or defaulted (false). Persisted to storage so that clusters explicitly
     * pinned to the default version (e.g. 1.29) resolve to their pinned image across restarts
     * rather than falling back to the unversioned default image. Omitted from AWS API responses
     * by toClusterResponse in EksController.
     */
    @JsonProperty("explicitVersion")
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    private boolean explicitVersion;

    /**
     * Resolved Docker container/volume name for this cluster's k3s resources. In-memory only
     * (never part of the AWS response shape): assigned when the container is started, or
     * re-resolved deterministically from surviving Docker resources on restore.
     */
    @JsonIgnore
    private String dockerName;

    /** Instance type selected for the single shared node container. Internal persisted metadata. */
    @JsonProperty("nodeInstanceType")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String nodeInstanceType;

    /** Private IPv4 address leased for the cluster node from its VPC subnet. Internal persisted metadata. */
    @JsonProperty("nodePrivateIp")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String nodePrivateIp;

    /** The subnet {@link #nodePrivateIp} was leased from, kept apart from the editable subnet list. Internal persisted metadata. */
    @JsonProperty("nodeSubnetId")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String nodeSubnetId;

    /** The IPv4 /28 prefixes leased for the cluster node's pods in its subnet. Internal persisted metadata. */
    @JsonProperty("nodePodPrefixes")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<String> nodePodPrefixes;

    /**
     * Caller-supplied k3s arguments passed at creation via reserved floci tags.
     * Internal persisted metadata omitted from AWS API responses.
     */
    @JsonProperty("clusterArgs")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<String> clusterArgs;

    /**
     * Internal setting indicating whether the cluster was started with k3s's bundled
     * local-path provisioner and default StorageClass. Persisted to storage so restored
     * clusters preserve their storage behavior across container recreations.
     */
    @JsonProperty("defaultStorageClass")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean defaultStorageClass;

    /**
     * The Region that qualifies this cluster's Docker container and volume names, or null for a
     * name without one. Cluster names are unique only within a Region, so a cluster outside the
     * default Region, or one sharing its name with a cluster in another Region, is qualified.
     * Persisted because a restore re-derives the Docker name from the record, and a cluster
     * created before Region qualification must keep its unqualified name. Internal metadata
     * omitted from AWS API responses.
     */
    @JsonProperty("dockerNameRegion")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String dockerNameRegion;

    // Internal persisted map of joined EC2 instance IDs to their region.
    @JsonProperty("joinedInstanceIds")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> joinedInstanceIds;

    /**
     * Whether the cluster was created with EKS Auto Mode compute on, so that its node stands for Auto Mode's own
     * nodes; false for one that turned compute on later, whose node stands for the nodes it had, which Auto Mode leaves
     * as they were. Null for a cluster stored before Floci recorded it. Internal metadata omitted from AWS API
     * responses.
     */
    @JsonProperty("createdWithAutoModeCompute")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean createdWithAutoModeCompute;

    /**
     * The ARN of the IAM user or role that created the cluster, whose access entry EKS makes when the cluster has
     * access entries and {@code bootstrapClusterCreatorAdminPermissions} on: as it is created, or once an update turns
     * access entries on. Null for a cluster another kind of caller created, or one stored before Floci recorded it.
     * Internal metadata omitted from AWS API responses.
     */
    @JsonProperty("creatorPrincipalArn")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String creatorPrincipalArn;

    /**
     * The role ID or user ID IAM had for {@link #creatorPrincipalArn} as the cluster was created. EKS stores a
     * principal's ID with its access entry, so a principal deleted and created again under the same ARN, whose ID
     * differs, isn't the one the entry is for (the user guide: "Even though you don't see the IAM principal's roleID or
     * userID for an access entry, Amazon EKS stores it with the access entry"); the creator's entry is made for the
     * principal with this ID only. Null when IAM had no such principal. Internal metadata omitted from AWS API
     * responses.
     */
    @JsonProperty("creatorPrincipalId")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String creatorPrincipalId;

    private AccessConfig accessConfig;

    @JsonProperty("computeConfig")
    private ComputeConfig computeConfig;

    @JsonProperty("storageConfig")
    private StorageConfig storageConfig;

    @JsonProperty("upgradePolicy")
    private UpgradePolicy upgradePolicy;

    /** Whether DeleteCluster is refused; a cluster stored before Floci kept it reports false. */
    @JsonProperty("deletionProtection")
    private boolean deletionProtection;

    public boolean isDeletionProtection() { return deletionProtection; }
    public void setDeletionProtection(boolean deletionProtection) { this.deletionProtection = deletionProtection; }

    /** A cluster stored before Floci kept the policy reports EKS's default, which existing clusters were given too. */
    public UpgradePolicy getUpgradePolicy() { return upgradePolicy == null ? UpgradePolicy.DEFAULT : upgradePolicy; }
    public void setUpgradePolicy(UpgradePolicy upgradePolicy) { this.upgradePolicy = upgradePolicy; }

    /** Whether the cluster holds a policy of its own, which one stored before Floci kept the policy does not. */
    @JsonIgnore
    public boolean hasStoredUpgradePolicy() { return upgradePolicy != null; }

    public AccessConfig getAccessConfig() { return accessConfig; }
    public void setAccessConfig(AccessConfig accessConfig) { this.accessConfig = accessConfig; }

    public ComputeConfig getComputeConfig() { return computeConfig; }
    public void setComputeConfig(ComputeConfig computeConfig) { this.computeConfig = computeConfig; }

    public StorageConfig getStorageConfig() { return storageConfig; }
    public void setStorageConfig(StorageConfig storageConfig) { this.storageConfig = storageConfig; }

    public Map<String, String> getJoinedInstanceIds() {
        if (joinedInstanceIds != null && !(joinedInstanceIds instanceof ConcurrentHashMap)) {
            joinedInstanceIds = new ConcurrentHashMap<>(joinedInstanceIds);
        }
        return joinedInstanceIds;
    }

    public void setJoinedInstanceIds(Map<String, String> joinedInstanceIds) {
        this.joinedInstanceIds = joinedInstanceIds != null ? new ConcurrentHashMap<>(joinedInstanceIds) : null;
    }

    public synchronized void recordJoinedInstance(String instanceId, String region) {
        if (joinedInstanceIds == null) {
            joinedInstanceIds = new ConcurrentHashMap<>();
        }
        joinedInstanceIds.put(instanceId, region);
    }

    public Cluster() {}

    public Boolean getCreatedWithAutoModeCompute() { return createdWithAutoModeCompute; }
    public void setCreatedWithAutoModeCompute(Boolean createdWithAutoModeCompute) {
        this.createdWithAutoModeCompute = createdWithAutoModeCompute;
    }

    public String getCreatorPrincipalArn() { return creatorPrincipalArn; }
    public void setCreatorPrincipalArn(String creatorPrincipalArn) { this.creatorPrincipalArn = creatorPrincipalArn; }
    public String getCreatorPrincipalId() { return creatorPrincipalId; }
    public void setCreatorPrincipalId(String creatorPrincipalId) { this.creatorPrincipalId = creatorPrincipalId; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getArn() { return arn; }
    public void setArn(String arn) { this.arn = arn; }

    public String getClientRequestToken() { return clientRequestToken; }
    public void setClientRequestToken(String clientRequestToken) { this.clientRequestToken = clientRequestToken; }

    public JsonNode getCreateRequest() { return createRequest; }
    public void setCreateRequest(JsonNode createRequest) { this.createRequest = createRequest; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public String getVersion() { return version; }
    public void setVersion(String version) { this.version = version; }

    public String getEndpoint() { return endpoint; }
    public void setEndpoint(String endpoint) { this.endpoint = endpoint; }

    public String getRoleArn() { return roleArn; }
    public void setRoleArn(String roleArn) { this.roleArn = roleArn; }

    public ResourcesVpcConfig getResourcesVpcConfig() { return resourcesVpcConfig; }
    public void setResourcesVpcConfig(ResourcesVpcConfig resourcesVpcConfig) { this.resourcesVpcConfig = resourcesVpcConfig; }

    public KubernetesNetworkConfig getKubernetesNetworkConfig() { return kubernetesNetworkConfig; }
    public void setKubernetesNetworkConfig(KubernetesNetworkConfig kubernetesNetworkConfig) { this.kubernetesNetworkConfig = kubernetesNetworkConfig; }

    public ClusterStatus getStatus() { return status; }
    public void setStatus(ClusterStatus status) { this.status = status; }

    public CertificateAuthority getCertificateAuthority() { return certificateAuthority; }
    public void setCertificateAuthority(CertificateAuthority certificateAuthority) { this.certificateAuthority = certificateAuthority; }

    public ClusterIdentity getIdentity() { return identity; }
    public void setIdentity(ClusterIdentity identity) { this.identity = identity; }

    public String getPlatformVersion() { return platformVersion; }
    public void setPlatformVersion(String platformVersion) { this.platformVersion = platformVersion; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags; }

    public String getContainerId() { return containerId; }
    public void setContainerId(String containerId) { this.containerId = containerId; }

    public String getNodeInstanceType() { return nodeInstanceType; }
    public void setNodeInstanceType(String nodeInstanceType) { this.nodeInstanceType = nodeInstanceType; }

    public String getNodeSubnetId() { return nodeSubnetId; }
    public void setNodeSubnetId(String nodeSubnetId) { this.nodeSubnetId = nodeSubnetId; }
    public String getNodePrivateIp() { return nodePrivateIp; }
    public void setNodePrivateIp(String nodePrivateIp) { this.nodePrivateIp = nodePrivateIp; }

    public List<String> getNodePodPrefixes() { return nodePodPrefixes; }
    public void setNodePodPrefixes(List<String> nodePodPrefixes) { this.nodePodPrefixes = nodePodPrefixes; }

    public List<String> getClusterArgs() { return clusterArgs; }
    public void setClusterArgs(List<String> clusterArgs) { this.clusterArgs = clusterArgs; }

    public String getAccountId() { return accountId; }
    public void setAccountId(String accountId) { this.accountId = accountId; }

    public String getInternalEndpoint() { return internalEndpoint; }
    public void setInternalEndpoint(String internalEndpoint) { this.internalEndpoint = internalEndpoint; }

    public int getHostPort() { return hostPort; }
    public void setHostPort(int hostPort) { this.hostPort = hostPort; }

    public Logging getLogging() { return logging; }
    public void setLogging(Logging logging) { this.logging = logging; }

    public List<EncryptionConfig> getEncryptionConfig() { return encryptionConfig; }
    public void setEncryptionConfig(List<EncryptionConfig> encryptionConfig) { this.encryptionConfig = encryptionConfig; }

    public String getDockerName() { return dockerName; }
    public void setDockerName(String dockerName) { this.dockerName = dockerName; }

    public String getDockerNameRegion() { return dockerNameRegion; }
    public void setDockerNameRegion(String dockerNameRegion) { this.dockerNameRegion = dockerNameRegion; }

    public String getPodCidr() { return podCidr; }
    public void setPodCidr(String podCidr) { this.podCidr = podCidr; }

    public boolean isExplicitVersion() { return explicitVersion; }
    public void setExplicitVersion(boolean explicitVersion) { this.explicitVersion = explicitVersion; }

    public boolean isFinalizePending() { return finalizePending; }
    public void setFinalizePending(boolean finalizePending) { this.finalizePending = finalizePending; }

    public Boolean getDefaultStorageClass() { return defaultStorageClass; }
    public void setDefaultStorageClass(Boolean defaultStorageClass) { this.defaultStorageClass = defaultStorageClass; }

    public Cluster copy() {
        Cluster c = new Cluster();
        c.name = this.name;
        c.arn = this.arn;
        c.clientRequestToken = this.clientRequestToken;
        c.createRequest = this.createRequest;
        c.createdAt = this.createdAt;
        c.version = this.version;
        c.endpoint = this.endpoint;
        c.roleArn = this.roleArn;
        c.resourcesVpcConfig = this.resourcesVpcConfig;
        c.kubernetesNetworkConfig = this.kubernetesNetworkConfig;
        c.logging = this.logging;
        c.encryptionConfig = this.encryptionConfig;
        c.status = this.status;
        c.certificateAuthority = this.certificateAuthority;
        c.identity = this.identity;
        c.platformVersion = this.platformVersion;
        c.tags = this.tags;
        c.containerId = this.containerId;
        c.accountId = this.accountId;
        c.internalEndpoint = this.internalEndpoint;
        c.hostPort = this.hostPort;
        c.podCidr = this.podCidr;
        c.finalizePending = this.finalizePending;
        c.explicitVersion = this.explicitVersion;
        c.dockerName = this.dockerName;
        c.dockerNameRegion = this.dockerNameRegion;
        c.nodeInstanceType = this.nodeInstanceType;
        c.nodePrivateIp = this.nodePrivateIp;
        c.nodeSubnetId = this.nodeSubnetId;
        c.nodePodPrefixes = this.nodePodPrefixes != null ? new ArrayList<>(this.nodePodPrefixes) : null;
        c.clusterArgs = this.clusterArgs != null ? new ArrayList<>(this.clusterArgs) : null;
        c.defaultStorageClass = this.defaultStorageClass;
        c.joinedInstanceIds = this.joinedInstanceIds != null ? new ConcurrentHashMap<>(this.joinedInstanceIds) : null;
        c.createdWithAutoModeCompute = this.createdWithAutoModeCompute;
        c.creatorPrincipalArn = this.creatorPrincipalArn;
        c.creatorPrincipalId = this.creatorPrincipalId;
        c.accessConfig = this.accessConfig;
        c.computeConfig = this.computeConfig;
        c.storageConfig = this.storageConfig;
        c.upgradePolicy = this.upgradePolicy;
        c.deletionProtection = this.deletionProtection;
        return c;
    }
}
