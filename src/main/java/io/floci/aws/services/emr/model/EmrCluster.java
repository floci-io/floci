package io.floci.aws.services.emr.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * An EMR cluster (job flow). State machine:
 * STARTING → BOOTSTRAPPING → RUNNING → WAITING (and back to RUNNING for added steps), then
 * → TERMINATING → TERMINATED, or TERMINATED_WITH_ERRORS when a failed step or bootstrap action ended it.
 * Steps, instance groups and fleets are stored as nested lists. Complex sub-structures
 * (ec2 attributes, applications, configurations) are stored as raw JSON strings.
 */
@RegisterForReflection
public class EmrCluster {

    private String id;
    private String name;
    private String state = "STARTING";
    private String stateChangeReasonCode;
    private String stateChangeMessage;
    private String releaseLabel;
    private String logUri;
    private String serviceRole;
    private String jobFlowRole;
    private String autoScalingRole;
    private String scaleDownBehavior;
    private String securityConfiguration;
    private String customAmiId;
    private String masterPublicDnsName;
    private String clusterArn;
    private String instanceCollectionType;
    private boolean terminationProtected;
    private boolean visibleToAllUsers = true;
    private boolean autoTerminate;
    private boolean unhealthyNodeReplacement;
    private boolean keepJobFlowAliveWhenNoSteps;
    // RunJobFlow's SessionEnabled: whether the cluster takes Spark Connect sessions.
    private boolean sessionEnabled;
    // Whether its security configuration turned on runtime roles as it was created; null for a cluster stored before
    // Floci kept it.
    private Boolean runtimeRoleEnabled;
    // Whether its security configuration allowed only IMDSv2 as it was created; null for a cluster stored before Floci
    // kept it.
    private Boolean imdsV2Only;
    // The configurations its security configuration gave its nodes as it was created, raw JSON; null where it gave
    // none, or for a cluster stored before Floci kept them.
    private String securityConfigurations;
    // Where its security configuration's in-transit encryption had its PEM certificates as it was created, an s3://
    // path or an S3 ARN; null where it had none, or for a cluster stored before Floci kept it.
    private String tlsCertificates;
    private int normalizedInstanceHours;
    private int stepConcurrencyLevel = 1;
    private int ebsRootVolumeSize;
    // RunJobFlow's root volume IOPS and throughput; null when not given.
    private Integer ebsRootVolumeIops;
    private Integer ebsRootVolumeThroughput;
    // The Amazon Linux release asked for, else the release's latest; null when neither is known.
    private String osReleaseLabel;
    private String logEncryptionKmsKeyId;
    private String repoUpgradeOnBoot;
    // The realm of the cluster's KerberosAttributes, and nothing else of them: their passwords are never kept.
    private String kerberosRealm;
    // Whether its KerberosAttributes named a CrossRealmTrustPrincipalPassword, which RunJobFlow checks against its
    // security configuration; never the password. Null for a cluster stored before Floci kept it.
    private Boolean kerberosCrossRealmTrust;
    // Its PlacementGroupConfigs and MonitoringConfiguration as given, raw JSON; null when none.
    private String placementGroups;
    private String monitoringConfiguration;
    private String ec2Attributes;
    private String applications;
    private String configurations;
    // The cluster's BootstrapActions (BootstrapActionConfig list) as given, raw JSON; null when none.
    private String bootstrapActions;
    // Whether the docker runner mode is running the cluster's bootstrap actions, and the image they left, which
    // its steps run in; Floci's own, as the API has neither.
    private boolean bootstrapInContainer;
    private String bootstrapImage;
    // Whether that image holds what a node needs to run YARN, which an image from an earlier Floci may not; Floci's own.
    private boolean bootstrapImageRunsYarn;
    // Whether that image holds EMR's Flink, which one made while Floci had it off does not; Floci's own.
    private boolean bootstrapImageHasFlink;
    // Whether that image holds Floci's Sqoop, which one made while Floci had it off does not; Floci's own.
    private boolean bootstrapImageHasSqoop;
    // Whether that image holds Floci's Zeppelin, which one made while Floci had it off does not; Floci's own.
    private boolean bootstrapImageHasZeppelin;
    // Whether that image holds Floci's Oozie, which one made while Floci had it off does not; Floci's own.
    private boolean bootstrapImageHasOozie;
    // The image each core or task node's own bootstrap left, which it runs from, by node id, and those of the nodes the
    // cluster no longer has, which one being decommissioned may still run from, until the cluster ends; Floci's own.
    private Map<String, String> nodeBootstrapImages = new LinkedHashMap<>();
    private List<String> retiredBootstrapImages = new ArrayList<>();
    // Whether the docker runner mode has made the cluster's storage, which goes once the cluster has ended; Floci's
    // own, as the API has none.
    private boolean storageCreated;
    // The core nodes the cluster was created with, which its HDFS's copies of a block follow; Floci's own, as the API
    // has none.
    private int provisionedCoreNodes;
    // The cluster's ManagedScalingPolicy and AutoTerminationPolicy as given, raw JSON; null when none.
    private String managedScalingPolicy;
    private String autoTerminationPolicy;
    // Floci's own, for the idle time its AutoTerminationPolicy counts: when its policy was last put, null while it has
    // none; when the last of its notebook executions that no longer run ended; those that run by time, by id, with
    // when each ends; and the runs on it, by id, that run until they end.
    private Instant autoTerminationSince;
    private Instant workEndedAt;
    private Map<String, Instant> workUntil = new LinkedHashMap<>();
    private Set<String> workRunning = new LinkedHashSet<>();
    private String region;
    private Instant creationDateTime;
    private Instant readyDateTime;
    private Instant endDateTime;
    // When the cluster began TERMINATING; Floci's own, as the API's Timeline has no such time.
    private Instant terminatingDateTime;
    // Status.ErrorDetails: the errors that ended the cluster, empty unless one of those with an ErrorDetail code did.
    private List<EmrErrorDetail> errorDetails = new ArrayList<>();
    private volatile Map<String, String> tags = new LinkedHashMap<>();
    private List<EmrStep> steps = new ArrayList<>();
    private List<EmrInstanceGroup> instanceGroups = new ArrayList<>();
    private List<EmrInstanceFleet> instanceFleets = new ArrayList<>();

    public EmrCluster() {}

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getState() { return state; }
    public void setState(String state) { this.state = state; }

    public String getStateChangeReasonCode() { return stateChangeReasonCode; }
    public void setStateChangeReasonCode(String stateChangeReasonCode) {
        this.stateChangeReasonCode = stateChangeReasonCode;
    }

    public String getStateChangeMessage() { return stateChangeMessage; }
    public void setStateChangeMessage(String stateChangeMessage) { this.stateChangeMessage = stateChangeMessage; }

    public String getReleaseLabel() { return releaseLabel; }
    public void setReleaseLabel(String releaseLabel) { this.releaseLabel = releaseLabel; }

    public String getLogUri() { return logUri; }
    public void setLogUri(String logUri) { this.logUri = logUri; }

    public String getServiceRole() { return serviceRole; }
    public void setServiceRole(String serviceRole) { this.serviceRole = serviceRole; }

    public String getJobFlowRole() { return jobFlowRole; }
    public void setJobFlowRole(String jobFlowRole) { this.jobFlowRole = jobFlowRole; }

    public String getAutoScalingRole() { return autoScalingRole; }
    public void setAutoScalingRole(String autoScalingRole) { this.autoScalingRole = autoScalingRole; }

    public String getScaleDownBehavior() { return scaleDownBehavior; }
    public void setScaleDownBehavior(String scaleDownBehavior) { this.scaleDownBehavior = scaleDownBehavior; }

    public String getSecurityConfiguration() { return securityConfiguration; }
    public void setSecurityConfiguration(String securityConfiguration) {
        this.securityConfiguration = securityConfiguration;
    }

    public String getCustomAmiId() { return customAmiId; }
    public void setCustomAmiId(String customAmiId) { this.customAmiId = customAmiId; }

    public String getMasterPublicDnsName() { return masterPublicDnsName; }
    public void setMasterPublicDnsName(String masterPublicDnsName) {
        this.masterPublicDnsName = masterPublicDnsName;
    }

    public String getClusterArn() { return clusterArn; }
    public void setClusterArn(String clusterArn) { this.clusterArn = clusterArn; }

    public String getInstanceCollectionType() { return instanceCollectionType; }
    public void setInstanceCollectionType(String instanceCollectionType) {
        this.instanceCollectionType = instanceCollectionType;
    }

    public boolean isTerminationProtected() { return terminationProtected; }
    public void setTerminationProtected(boolean terminationProtected) {
        this.terminationProtected = terminationProtected;
    }

    public boolean isVisibleToAllUsers() { return visibleToAllUsers; }
    public void setVisibleToAllUsers(boolean visibleToAllUsers) { this.visibleToAllUsers = visibleToAllUsers; }

    public boolean isAutoTerminate() { return autoTerminate; }
    public void setAutoTerminate(boolean autoTerminate) { this.autoTerminate = autoTerminate; }

    public boolean isUnhealthyNodeReplacement() { return unhealthyNodeReplacement; }
    public void setUnhealthyNodeReplacement(boolean unhealthyNodeReplacement) {
        this.unhealthyNodeReplacement = unhealthyNodeReplacement;
    }

    public boolean isKeepJobFlowAliveWhenNoSteps() { return keepJobFlowAliveWhenNoSteps; }
    public void setKeepJobFlowAliveWhenNoSteps(boolean keepJobFlowAliveWhenNoSteps) {
        this.keepJobFlowAliveWhenNoSteps = keepJobFlowAliveWhenNoSteps;
    }

    public int getNormalizedInstanceHours() { return normalizedInstanceHours; }
    public void setNormalizedInstanceHours(int normalizedInstanceHours) {
        this.normalizedInstanceHours = normalizedInstanceHours;
    }

    public int getStepConcurrencyLevel() { return stepConcurrencyLevel; }
    public void setStepConcurrencyLevel(int stepConcurrencyLevel) {
        this.stepConcurrencyLevel = stepConcurrencyLevel;
    }

    public int getEbsRootVolumeSize() { return ebsRootVolumeSize; }
    public void setEbsRootVolumeSize(int ebsRootVolumeSize) { this.ebsRootVolumeSize = ebsRootVolumeSize; }

    public Integer getEbsRootVolumeIops() { return ebsRootVolumeIops; }
    public void setEbsRootVolumeIops(Integer ebsRootVolumeIops) { this.ebsRootVolumeIops = ebsRootVolumeIops; }

    public Integer getEbsRootVolumeThroughput() { return ebsRootVolumeThroughput; }
    public void setEbsRootVolumeThroughput(Integer ebsRootVolumeThroughput) {
        this.ebsRootVolumeThroughput = ebsRootVolumeThroughput;
    }

    public String getOsReleaseLabel() { return osReleaseLabel; }
    public void setOsReleaseLabel(String osReleaseLabel) { this.osReleaseLabel = osReleaseLabel; }

    public String getLogEncryptionKmsKeyId() { return logEncryptionKmsKeyId; }
    public void setLogEncryptionKmsKeyId(String logEncryptionKmsKeyId) {
        this.logEncryptionKmsKeyId = logEncryptionKmsKeyId;
    }

    public String getRepoUpgradeOnBoot() { return repoUpgradeOnBoot; }
    public void setRepoUpgradeOnBoot(String repoUpgradeOnBoot) { this.repoUpgradeOnBoot = repoUpgradeOnBoot; }

    public String getKerberosRealm() { return kerberosRealm; }
    public void setKerberosRealm(String kerberosRealm) { this.kerberosRealm = kerberosRealm; }

    public Boolean getKerberosCrossRealmTrust() { return kerberosCrossRealmTrust; }
    public void setKerberosCrossRealmTrust(Boolean kerberosCrossRealmTrust) {
        this.kerberosCrossRealmTrust = kerberosCrossRealmTrust;
    }

    public String getPlacementGroups() { return placementGroups; }
    public void setPlacementGroups(String placementGroups) { this.placementGroups = placementGroups; }

    public String getMonitoringConfiguration() { return monitoringConfiguration; }
    public void setMonitoringConfiguration(String monitoringConfiguration) {
        this.monitoringConfiguration = monitoringConfiguration;
    }

    public String getEc2Attributes() { return ec2Attributes; }
    public void setEc2Attributes(String ec2Attributes) { this.ec2Attributes = ec2Attributes; }

    public String getApplications() { return applications; }
    public void setApplications(String applications) { this.applications = applications; }

    public String getConfigurations() { return configurations; }
    public void setConfigurations(String configurations) { this.configurations = configurations; }

    public String getBootstrapActions() { return bootstrapActions; }
    public void setBootstrapActions(String bootstrapActions) { this.bootstrapActions = bootstrapActions; }

    public boolean isBootstrapInContainer() { return bootstrapInContainer; }
    public void setBootstrapInContainer(boolean bootstrapInContainer) {
        this.bootstrapInContainer = bootstrapInContainer;
    }

    public String getBootstrapImage() { return bootstrapImage; }
    public void setBootstrapImage(String bootstrapImage) { this.bootstrapImage = bootstrapImage; }

    public Map<String, String> getNodeBootstrapImages() { return nodeBootstrapImages; }
    public void setNodeBootstrapImages(Map<String, String> nodeBootstrapImages) {
        this.nodeBootstrapImages = nodeBootstrapImages != null ? nodeBootstrapImages : new LinkedHashMap<>();
    }

    public List<String> getRetiredBootstrapImages() { return retiredBootstrapImages; }
    public void setRetiredBootstrapImages(List<String> retiredBootstrapImages) {
        this.retiredBootstrapImages = retiredBootstrapImages != null ? retiredBootstrapImages : new ArrayList<>();
    }

    public boolean isBootstrapImageRunsYarn() { return bootstrapImageRunsYarn; }
    public void setBootstrapImageRunsYarn(boolean bootstrapImageRunsYarn) {
        this.bootstrapImageRunsYarn = bootstrapImageRunsYarn;
    }

    public boolean isBootstrapImageHasFlink() { return bootstrapImageHasFlink; }
    public void setBootstrapImageHasFlink(boolean bootstrapImageHasFlink) {
        this.bootstrapImageHasFlink = bootstrapImageHasFlink;
    }

    public boolean isBootstrapImageHasSqoop() { return bootstrapImageHasSqoop; }
    public void setBootstrapImageHasSqoop(boolean bootstrapImageHasSqoop) {
        this.bootstrapImageHasSqoop = bootstrapImageHasSqoop;
    }

    public boolean isBootstrapImageHasZeppelin() { return bootstrapImageHasZeppelin; }
    public void setBootstrapImageHasZeppelin(boolean bootstrapImageHasZeppelin) {
        this.bootstrapImageHasZeppelin = bootstrapImageHasZeppelin;
    }

    public boolean isBootstrapImageHasOozie() { return bootstrapImageHasOozie; }
    public void setBootstrapImageHasOozie(boolean bootstrapImageHasOozie) {
        this.bootstrapImageHasOozie = bootstrapImageHasOozie;
    }

    public boolean isStorageCreated() { return storageCreated; }
    public void setStorageCreated(boolean storageCreated) { this.storageCreated = storageCreated; }

    public int getProvisionedCoreNodes() { return provisionedCoreNodes; }
    public void setProvisionedCoreNodes(int provisionedCoreNodes) { this.provisionedCoreNodes = provisionedCoreNodes; }

    public String getManagedScalingPolicy() { return managedScalingPolicy; }
    public void setManagedScalingPolicy(String managedScalingPolicy) { this.managedScalingPolicy = managedScalingPolicy; }

    public String getAutoTerminationPolicy() { return autoTerminationPolicy; }
    public void setAutoTerminationPolicy(String autoTerminationPolicy) { this.autoTerminationPolicy = autoTerminationPolicy; }

    public Instant getAutoTerminationSince() { return autoTerminationSince; }
    public void setAutoTerminationSince(Instant autoTerminationSince) {
        this.autoTerminationSince = autoTerminationSince;
    }

    public Instant getWorkEndedAt() { return workEndedAt; }
    public void setWorkEndedAt(Instant workEndedAt) { this.workEndedAt = workEndedAt; }

    public Map<String, Instant> getWorkUntil() { return workUntil; }
    public void setWorkUntil(Map<String, Instant> workUntil) {
        this.workUntil = workUntil != null ? workUntil : new LinkedHashMap<>();
    }

    public Set<String> getWorkRunning() { return workRunning; }
    public void setWorkRunning(Set<String> workRunning) {
        this.workRunning = workRunning != null ? workRunning : new LinkedHashSet<>();
    }

    public String getRegion() { return region; }
    public void setRegion(String region) { this.region = region; }

    public Instant getCreationDateTime() { return creationDateTime; }
    public void setCreationDateTime(Instant creationDateTime) { this.creationDateTime = creationDateTime; }

    public Instant getReadyDateTime() { return readyDateTime; }
    public void setReadyDateTime(Instant readyDateTime) { this.readyDateTime = readyDateTime; }

    public Instant getEndDateTime() { return endDateTime; }
    public void setEndDateTime(Instant endDateTime) { this.endDateTime = endDateTime; }

    public Instant getTerminatingDateTime() { return terminatingDateTime; }
    public void setTerminatingDateTime(Instant terminatingDateTime) { this.terminatingDateTime = terminatingDateTime; }

    public List<EmrErrorDetail> getErrorDetails() { return errorDetails; }
    public void setErrorDetails(List<EmrErrorDetail> errorDetails) { this.errorDetails = errorDetails; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags; }

    public List<EmrStep> getSteps() { return steps; }
    public void setSteps(List<EmrStep> steps) { this.steps = steps; }

    public List<EmrInstanceGroup> getInstanceGroups() { return instanceGroups; }
    public void setInstanceGroups(List<EmrInstanceGroup> instanceGroups) { this.instanceGroups = instanceGroups; }

    public List<EmrInstanceFleet> getInstanceFleets() { return instanceFleets; }
    public void setInstanceFleets(List<EmrInstanceFleet> instanceFleets) { this.instanceFleets = instanceFleets; }

    public boolean isSessionEnabled() { return sessionEnabled; }
    public void setSessionEnabled(boolean sessionEnabled) { this.sessionEnabled = sessionEnabled; }

    public Boolean getRuntimeRoleEnabled() { return runtimeRoleEnabled; }
    public void setRuntimeRoleEnabled(Boolean runtimeRoleEnabled) { this.runtimeRoleEnabled = runtimeRoleEnabled; }

    public Boolean getImdsV2Only() { return imdsV2Only; }
    public void setImdsV2Only(Boolean imdsV2Only) { this.imdsV2Only = imdsV2Only; }

    public String getSecurityConfigurations() { return securityConfigurations; }
    public void setSecurityConfigurations(String securityConfigurations) {
        this.securityConfigurations = securityConfigurations;
    }

    public String getTlsCertificates() { return tlsCertificates; }
    public void setTlsCertificates(String tlsCertificates) { this.tlsCertificates = tlsCertificates; }
}
