package io.floci.aws.services.autoscaling.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class AsgInstance {

    private String instanceId;
    private String availabilityZone;
    private String replacedBy;
    // Pending | InService | EnteringStandby | Standby | Terminating | Terminated | Detached
    private String lifecycleState;
    private String healthStatus;     // Healthy | Unhealthy
    private String launchConfigurationName;
    private String launchTemplateId;
    private String launchTemplateName;
    private String launchTemplateVersion;
    private String instanceType;
    private boolean protectedFromScaleIn;
    // The EnterStandby or ExitStandby activity the reconciler completes when this instance finishes moving
    // into or out of standby; null otherwise, and for members stored before standby was supported.
    private String standbyActivityId;
    // When the member last entered InService, which starts its health check grace period; null before that, and
    // for members stored before it was recorded.
    private Instant inServiceSince;

    public AsgInstance() {}

    public String getInstanceId() { return instanceId; }
    public void setInstanceId(String v) { this.instanceId = v; }

    public String getAvailabilityZone() { return availabilityZone; }
    public void setAvailabilityZone(String v) { this.availabilityZone = v; }

    public String getLifecycleState() { return lifecycleState; }
    public void setLifecycleState(String v) { this.lifecycleState = v; }

    public String getHealthStatus() { return healthStatus; }
    public void setHealthStatus(String v) { this.healthStatus = v; }

    public String getLaunchConfigurationName() { return launchConfigurationName; }
    public void setLaunchConfigurationName(String v) { this.launchConfigurationName = v; }

    public String getLaunchTemplateId() { return launchTemplateId; }
    public void setLaunchTemplateId(String v) { this.launchTemplateId = v; }

    public String getLaunchTemplateName() { return launchTemplateName; }
    public void setLaunchTemplateName(String v) { this.launchTemplateName = v; }

    public String getLaunchTemplateVersion() { return launchTemplateVersion; }
    public void setLaunchTemplateVersion(String v) { this.launchTemplateVersion = v; }

    public String getInstanceType() { return instanceType; }
    public void setInstanceType(String v) { this.instanceType = v; }

    public boolean isProtectedFromScaleIn() { return protectedFromScaleIn; }
    public void setProtectedFromScaleIn(boolean v) { this.protectedFromScaleIn = v; }

    public String getStandbyActivityId() { return standbyActivityId; }
    public void setStandbyActivityId(String v) { this.standbyActivityId = v; }

    public Instant getInServiceSince() { return inServiceSince; }
    public void setInServiceSince(Instant v) { this.inServiceSince = v; }

    /** The member launched to take this one's place, which goes once that one is in service; null for most. */
    public String getReplacedBy() { return replacedBy; }
    public void setReplacedBy(String replacedBy) { this.replacedBy = replacedBy; }
}
