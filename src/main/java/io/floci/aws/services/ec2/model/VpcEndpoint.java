package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class VpcEndpoint {

    private String vpcEndpointId;
    private String vpcId;
    private String serviceName;
    private String vpcEndpointType = "Gateway";
    private String state = "available";
    private String ipAddressType = "ipv4";
    private Instant creationTimestamp;
    private String region;
    private List<String> routeTableIds = new ArrayList<>();
    private List<String> subnetIds = new ArrayList<>();
    private List<String> securityGroupIds = new ArrayList<>();
    private boolean privateDnsEnabled;
    private String policyDocument;
    // The unique id the policy keeps each role or user it names by, by the ARN it names it with, as IAM reads them when
    // the policy is saved. Left out of a stored record when empty.
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> policyPrincipalIds;
    /**
     * The addresses the caller pinned per subnet through {@code SubnetConfiguration}. AWS assigns
     * each one to the endpoint's network interface in that subnet, so this is read back from the
     * interfaces rather than from the endpoint. A subnet with no entry keeps the address floci
     * synthesizes for it.
     */
    private List<VpcEndpointSubnetConfiguration> subnetConfigurations = new ArrayList<>();
    private List<Tag> tags = new ArrayList<>();
    // The CreateVpcEndpoint ClientToken and the request it came with, kept so a retry can be told
    // from a reuse with other parameters. The tags are the request's, not the endpoint's current ones.
    private String clientToken;
    private List<String> requestParameters = new ArrayList<>();
    private Map<String, String> requestTags = new LinkedHashMap<>();

    public VpcEndpoint() {}

    public String getVpcEndpointId() { return vpcEndpointId; }
    public void setVpcEndpointId(String vpcEndpointId) { this.vpcEndpointId = vpcEndpointId; }

    public String getVpcId() { return vpcId; }
    public void setVpcId(String vpcId) { this.vpcId = vpcId; }

    public String getServiceName() { return serviceName; }
    public void setServiceName(String serviceName) { this.serviceName = serviceName; }

    public String getVpcEndpointType() { return vpcEndpointType; }
    public void setVpcEndpointType(String vpcEndpointType) { this.vpcEndpointType = vpcEndpointType; }

    public String getState() { return state; }
    public void setState(String state) { this.state = state; }

    public String getIpAddressType() { return ipAddressType; }
    public void setIpAddressType(String ipAddressType) { this.ipAddressType = ipAddressType; }

    public Instant getCreationTimestamp() { return creationTimestamp; }
    public void setCreationTimestamp(Instant creationTimestamp) { this.creationTimestamp = creationTimestamp; }

    public String getRegion() { return region; }
    public void setRegion(String region) { this.region = region; }

    public List<String> getRouteTableIds() { return routeTableIds; }
    public void setRouteTableIds(List<String> routeTableIds) { this.routeTableIds = routeTableIds; }

    public List<String> getSubnetIds() { return subnetIds; }
    public void setSubnetIds(List<String> subnetIds) { this.subnetIds = subnetIds; }

    public List<String> getSecurityGroupIds() { return securityGroupIds; }
    public void setSecurityGroupIds(List<String> securityGroupIds) { this.securityGroupIds = securityGroupIds; }

    public boolean isPrivateDnsEnabled() { return privateDnsEnabled; }
    public void setPrivateDnsEnabled(boolean privateDnsEnabled) { this.privateDnsEnabled = privateDnsEnabled; }

    public String getPolicyDocument() { return policyDocument; }
    public void setPolicyDocument(String policyDocument) { this.policyDocument = policyDocument; }

    public Map<String, String> getPolicyPrincipalIds() { return policyPrincipalIds; }
    public void setPolicyPrincipalIds(Map<String, String> policyPrincipalIds) {
        this.policyPrincipalIds = policyPrincipalIds;
    }

    public List<VpcEndpointSubnetConfiguration> getSubnetConfigurations() { return subnetConfigurations; }
    public void setSubnetConfigurations(List<VpcEndpointSubnetConfiguration> subnetConfigurations) {
        this.subnetConfigurations = subnetConfigurations;
    }

    public List<Tag> getTags() { return tags; }
    public void setTags(List<Tag> tags) { this.tags = tags; }

    public String getClientToken() { return clientToken; }
    public void setClientToken(String clientToken) { this.clientToken = clientToken; }

    public List<String> getRequestParameters() { return requestParameters; }
    public void setRequestParameters(List<String> value) { requestParameters = new ArrayList<>(value); }

    public Map<String, String> getRequestTags() { return requestTags; }
    public void setRequestTags(Map<String, String> requestTags) { this.requestTags = requestTags; }
}
