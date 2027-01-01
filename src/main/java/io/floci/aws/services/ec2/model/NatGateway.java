package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class NatGateway {

    private String natGatewayId;
    private String subnetId;
    private String vpcId;
    private String allocationId;
    private String state = "available";
    private String connectivityType = "public";
    // Null, as in records stored before regional gateways existed, means zonal.
    private String availabilityMode;
    // Regional gateways only: whether the gateway follows the VPC's subnets, and its own route table.
    private boolean autoProvisionZones;
    private String routeTableId;
    private String failureCode;
    private String failureMessage;
    private Instant createTime;
    private String region;
    private List<NatGatewayAddress> natGatewayAddresses = new ArrayList<>();
    private List<Tag> tags = new ArrayList<>();
    // The CreateNatGateway ClientToken and the request it came with, kept so a retry can be told
    // from a reuse with other parameters. The tags are the request's, not the gateway's current ones.
    private String clientToken;
    private List<String> requestParameters = new ArrayList<>();
    private Map<String, String> requestTags = new LinkedHashMap<>();

    public NatGateway() {}

    public String getNatGatewayId() { return natGatewayId; }
    public void setNatGatewayId(String natGatewayId) { this.natGatewayId = natGatewayId; }

    public String getSubnetId() { return subnetId; }
    public void setSubnetId(String subnetId) { this.subnetId = subnetId; }

    public String getVpcId() { return vpcId; }
    public void setVpcId(String vpcId) { this.vpcId = vpcId; }

    public String getAllocationId() { return allocationId; }
    public void setAllocationId(String allocationId) { this.allocationId = allocationId; }

    public String getState() { return state; }
    public void setState(String state) { this.state = state; }

    public String getFailureCode() { return failureCode; }
    public void setFailureCode(String failureCode) { this.failureCode = failureCode; }

    public String getFailureMessage() { return failureMessage; }
    public void setFailureMessage(String failureMessage) { this.failureMessage = failureMessage; }

    public String getConnectivityType() { return connectivityType; }
    public void setConnectivityType(String connectivityType) { this.connectivityType = connectivityType; }

    public String getAvailabilityMode() { return availabilityMode; }
    public void setAvailabilityMode(String availabilityMode) { this.availabilityMode = availabilityMode; }

    public boolean isAutoProvisionZones() { return autoProvisionZones; }
    public void setAutoProvisionZones(boolean autoProvisionZones) { this.autoProvisionZones = autoProvisionZones; }

    public String getRouteTableId() { return routeTableId; }
    public void setRouteTableId(String routeTableId) { this.routeTableId = routeTableId; }

    public Instant getCreateTime() { return createTime; }
    public void setCreateTime(Instant createTime) { this.createTime = createTime; }

    public String getRegion() { return region; }
    public void setRegion(String region) { this.region = region; }

    public List<NatGatewayAddress> getNatGatewayAddresses() { return natGatewayAddresses; }
    public void setNatGatewayAddresses(List<NatGatewayAddress> natGatewayAddresses) { this.natGatewayAddresses = natGatewayAddresses; }

    public List<Tag> getTags() { return tags; }
    public void setTags(List<Tag> tags) { this.tags = tags; }

    public String getClientToken() { return clientToken; }
    public void setClientToken(String clientToken) { this.clientToken = clientToken; }

    public List<String> getRequestParameters() { return requestParameters; }
    public void setRequestParameters(List<String> value) { requestParameters = new ArrayList<>(value); }

    public Map<String, String> getRequestTags() { return requestTags; }
    public void setRequestTags(Map<String, String> requestTags) { this.requestTags = requestTags; }
}
