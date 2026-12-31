package io.floci.aws.services.autoscaling.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class AutoScalingGroup {

    private String autoScalingGroupName;
    private String autoScalingGroupArn;
    private String launchConfigurationName;
    private String launchTemplateId;
    private String launchTemplateName;
    private String launchTemplateVersion;
    private MixedInstancesPolicy mixedInstancesPolicy;
    private int minSize;
    private int maxSize;
    private int desiredCapacity;
    private int defaultCooldown = 300;
    // When a scaling policy last changed the capacity, or an instance was last launched or terminated.
    private volatile Instant cooldownStartedAt;
    // The cooldown of the policy whose execution last resized the group. Null after any other activity.
    private volatile Integer policyCooldown;
    private List<String> availabilityZones = new ArrayList<>();
    private List<String> subnetIds = new ArrayList<>();
    private List<String> loadBalancerNames = new ArrayList<>();
    private List<String> targetGroupARNs = new ArrayList<>();
    private String healthCheckType = "EC2";
    private int healthCheckGracePeriod = 0;
    private List<AsgInstance> instances = new ArrayList<>();
    private List<String> terminationPolicies = new ArrayList<>();
    private volatile SuspensionState suspensionState = new SuspensionState(List.of(), Map.of());
    // AttachTrafficSources (the modern elbv2/vpc-lattice ASG-to-load-balancer wiring API,
    // which aws_autoscaling_traffic_source_attachment uses instead of the older
    // AttachLoadBalancerTargetGroups) - identifier -> type ("elbv2", "elb", "vpc-lattice").
    private Map<String, String> trafficSourceTypeByIdentifier = new ConcurrentHashMap<>();
    private Instant createdTime;
    private String region;
    private Map<String, String> tags = new ConcurrentHashMap<>();
    private Map<String, Boolean> tagPropagateAtLaunch = new ConcurrentHashMap<>();
    private String status;  // null = active, "Delete in progress" = deleting
    // The four optional CreateAutoScalingGroup/UpdateAutoScalingGroup members below are boxed and
    // left null on purpose. DescribeAutoScalingGroups omits an unset optional member, so a
    // primitive field with an initialiser would leak that initialiser into the wire response for
    // every group that never set it.
    private String desiredCapacityType;
    private Boolean capacityRebalance;
    private Integer maxInstanceLifetime;
    private Integer defaultInstanceWarmup;
    private String serviceLinkedRoleArn;
    private InstanceMaintenancePolicy instanceMaintenancePolicy;
    private AvailabilityZoneDistribution availabilityZoneDistribution;
    private CapacityReservationSpecification capacityReservationSpecification;
    // Set only by EnableMetricsCollection/DisableMetricsCollection. 1Minute is the only granularity
    // the model allows, so the metric names are all that needs storing.
    private List<String> enabledMetrics = new ArrayList<>();
    // SNS topic ARN -> the notification types it is told of. Replaced whole, so a reader needs no lock.
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private volatile Map<String, List<String>> notificationTypesByTopic = Map.of();
    // The group EKS keeps for a managed node group. EKS owns its capacity: Auto Scaling never launches,
    // terminates or replaces its instances, which are the cluster's node.
    private boolean eksManaged;

    public AutoScalingGroup() {}

    public String getAutoScalingGroupName() { return autoScalingGroupName; }
    public void setAutoScalingGroupName(String v) { this.autoScalingGroupName = v; }

    public String getAutoScalingGroupArn() { return autoScalingGroupArn; }
    public void setAutoScalingGroupArn(String v) { this.autoScalingGroupArn = v; }

    public String getLaunchConfigurationName() { return launchConfigurationName; }
    public void setLaunchConfigurationName(String v) { this.launchConfigurationName = v; }

    public String getLaunchTemplateId() { return launchTemplateId; }
    public void setLaunchTemplateId(String v) { this.launchTemplateId = v; }

    public String getLaunchTemplateName() { return launchTemplateName; }
    public void setLaunchTemplateName(String v) { this.launchTemplateName = v; }

    public String getLaunchTemplateVersion() { return launchTemplateVersion; }
    public void setLaunchTemplateVersion(String v) { this.launchTemplateVersion = v; }

    public MixedInstancesPolicy getMixedInstancesPolicy() { return mixedInstancesPolicy; }
    public void setMixedInstancesPolicy(MixedInstancesPolicy v) { this.mixedInstancesPolicy = v; }

    public int getMinSize() { return minSize; }
    public void setMinSize(int v) { this.minSize = v; }

    public int getMaxSize() { return maxSize; }
    public void setMaxSize(int v) { this.maxSize = v; }

    public int getDesiredCapacity() { return desiredCapacity; }
    public void setDesiredCapacity(int v) { this.desiredCapacity = v; }

    public Instant getCooldownStartedAt() { return cooldownStartedAt; }
    public void setCooldownStartedAt(Instant v) { this.cooldownStartedAt = v; }

    public Integer getPolicyCooldown() { return policyCooldown; }
    public void setPolicyCooldown(Integer v) { this.policyCooldown = v; }

    public int getDefaultCooldown() { return defaultCooldown; }
    public void setDefaultCooldown(int v) { this.defaultCooldown = v; }

    public List<String> getAvailabilityZones() { return availabilityZones; }
    public void setAvailabilityZones(List<String> v) { this.availabilityZones = v; }

    public List<String> getSubnetIds() { return subnetIds; }
    public void setSubnetIds(List<String> v) { this.subnetIds = v; }

    public List<String> getLoadBalancerNames() { return loadBalancerNames; }
    public void setLoadBalancerNames(List<String> v) { this.loadBalancerNames = v; }

    public List<String> getTargetGroupARNs() { return targetGroupARNs; }
    public void setTargetGroupARNs(List<String> v) { this.targetGroupARNs = v; }

    public String getHealthCheckType() { return healthCheckType; }
    public void setHealthCheckType(String v) { this.healthCheckType = v; }

    public int getHealthCheckGracePeriod() { return healthCheckGracePeriod; }
    public void setHealthCheckGracePeriod(int v) { this.healthCheckGracePeriod = v; }

    public List<AsgInstance> getInstances() { return instances; }
    public void setInstances(List<AsgInstance> v) { this.instances = v; }

    public List<String> getTerminationPolicies() { return terminationPolicies; }
    public void setTerminationPolicies(List<String> v) { this.terminationPolicies = v; }

    /** One immutable view keeps a process name attached to its recorded suspension interval. */
    public record SuspensionState(List<String> processes, Map<String, Instant> times) {
        public SuspensionState {
            processes = processes == null ? List.of() : List.copyOf(processes);
            times = times == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(times));
        }
    }

    public List<String> getSuspendedProcesses() { return suspensionState.processes(); }
    public void setSuspendedProcesses(List<String> v) {
        suspensionState = new SuspensionState(v, suspensionState.times());
    }

    public Map<String, Instant> getSuspendedProcessTimes() { return suspensionState.times(); }
    public void setSuspendedProcessTimes(Map<String, Instant> v) {
        suspensionState = new SuspensionState(suspensionState.processes(), v);
    }

    public SuspensionState suspensionState() { return suspensionState; }
    public void updateSuspensionState(List<String> processes, Map<String, Instant> times) {
        suspensionState = new SuspensionState(processes, times);
    }

    public Map<String, String> getTrafficSourceTypeByIdentifier() { return trafficSourceTypeByIdentifier; }
    public void setTrafficSourceTypeByIdentifier(Map<String, String> v) { this.trafficSourceTypeByIdentifier = v; }

    public Instant getCreatedTime() { return createdTime; }
    public void setCreatedTime(Instant v) { this.createdTime = v; }

    public String getRegion() { return region; }
    public void setRegion(String v) { this.region = v; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> v) { this.tags = v; }

    public Map<String, Boolean> getTagPropagateAtLaunch() { return tagPropagateAtLaunch; }
    public void setTagPropagateAtLaunch(Map<String, Boolean> v) { this.tagPropagateAtLaunch = v; }

    public String getStatus() { return status; }
    public void setStatus(String v) { this.status = v; }

    public String getDesiredCapacityType() { return desiredCapacityType; }
    public void setDesiredCapacityType(String v) { this.desiredCapacityType = v; }

    public Boolean getCapacityRebalance() { return capacityRebalance; }
    public void setCapacityRebalance(Boolean v) { this.capacityRebalance = v; }

    public Integer getMaxInstanceLifetime() { return maxInstanceLifetime; }
    public void setMaxInstanceLifetime(Integer v) { this.maxInstanceLifetime = v; }

    public Integer getDefaultInstanceWarmup() { return defaultInstanceWarmup; }
    public void setDefaultInstanceWarmup(Integer v) { this.defaultInstanceWarmup = v; }

    public String getServiceLinkedRoleArn() { return serviceLinkedRoleArn; }
    public void setServiceLinkedRoleArn(String v) { this.serviceLinkedRoleArn = v; }

    public InstanceMaintenancePolicy getInstanceMaintenancePolicy() { return instanceMaintenancePolicy; }
    public void setInstanceMaintenancePolicy(InstanceMaintenancePolicy v) { this.instanceMaintenancePolicy = v; }

    public AvailabilityZoneDistribution getAvailabilityZoneDistribution() { return availabilityZoneDistribution; }
    public void setAvailabilityZoneDistribution(AvailabilityZoneDistribution v) { this.availabilityZoneDistribution = v; }

    public CapacityReservationSpecification getCapacityReservationSpecification() { return capacityReservationSpecification; }
    public void setCapacityReservationSpecification(CapacityReservationSpecification v) { this.capacityReservationSpecification = v; }

    public List<String> getEnabledMetrics() { return enabledMetrics; }
    public void setEnabledMetrics(List<String> v) { this.enabledMetrics = v != null ? new ArrayList<>(v) : new ArrayList<>(); }

    public Map<String, List<String>> getNotificationTypesByTopic() { return notificationTypesByTopic; }
    public void setNotificationTypesByTopic(Map<String, List<String>> v) {
        this.notificationTypesByTopic = v == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(v));
    }

    public boolean isEksManaged() { return eksManaged; }
    public void setEksManaged(boolean v) { this.eksManaged = v; }
}
