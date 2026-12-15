package io.floci.aws.services.ecs.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.HashMap;
import java.util.Map;

@RegisterForReflection
public class CapacityProvider {

    private String capacityProviderArn;
    private String name;
    private String status;
    /**
     * {@code CREATE_COMPLETE}, {@code DELETE_IN_PROGRESS} and the rest. Separate from
     * {@link #status}, whose only values are PROVISIONING, ACTIVE, DEPROVISIONING and INACTIVE:
     * the delete response reports progress before a describe reports completion.
     */
    private String updateStatus;
    private String type;
    private Map<String, Object> autoScalingGroupProvider;
    private volatile Map<String, String> tags = new HashMap<>();

    /** Deleted records remain available for explicit descriptions by name or ARN. */
    public boolean deleted() {
        return "INACTIVE".equals(status);
    }

    /** Returns a snapshot so the delete response and the stored terminal state stay distinct. */
    public CapacityProvider withStatus(String newStatus, String newUpdateStatus) {
        CapacityProvider copy = new CapacityProvider();
        copy.capacityProviderArn = capacityProviderArn;
        copy.name = name;
        copy.status = newStatus;
        copy.updateStatus = newUpdateStatus;
        copy.type = type;
        copy.autoScalingGroupProvider = autoScalingGroupProvider;
        copy.tags = tags;
        return copy;
    }

    public String getCapacityProviderArn() { return capacityProviderArn; }
    public void setCapacityProviderArn(String capacityProviderArn) { this.capacityProviderArn = capacityProviderArn; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getUpdateStatus() { return updateStatus; }
    public void setUpdateStatus(String updateStatus) { this.updateStatus = updateStatus; }

    public String getType() { return type; }
    public void setType(String type) { this.type = type; }

    public Map<String, Object> getAutoScalingGroupProvider() { return autoScalingGroupProvider; }
    public void setAutoScalingGroupProvider(Map<String, Object> autoScalingGroupProvider) {
        this.autoScalingGroupProvider = autoScalingGroupProvider;
    }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags; }
}
