package io.floci.aws.services.elbv2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class AvailabilityZone {

    private String subnetId;
    private String zoneName;
    /** The address of the load balancer's node in this subnet, with addresses in the VPC on; never reported. */
    private String nodeAddress;

    public AvailabilityZone() {}

    public String getSubnetId() { return subnetId; }
    public void setSubnetId(String subnetId) { this.subnetId = subnetId; }

    public String getZoneName() { return zoneName; }
    public void setZoneName(String zoneName) { this.zoneName = zoneName; }

    public String getNodeAddress() { return nodeAddress; }
    public void setNodeAddress(String nodeAddress) { this.nodeAddress = nodeAddress; }
}
