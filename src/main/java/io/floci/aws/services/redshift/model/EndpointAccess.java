package io.floci.aws.services.redshift.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * A Redshift-managed VPC endpoint of a provisioned cluster. Floci records it and creates no VPC endpoint or
 * network interface, so {@code address} and {@code port} are the cluster's own, read again on every answer.
 * {@code region} is the Region of its cluster, which no AWS response shows.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class EndpointAccess {

    private String endpointName;
    private String clusterIdentifier;
    private String region;
    private String resourceOwner;
    private String subnetGroupName;
    private String endpointStatus;
    private Instant endpointCreateTime;
    private String address;
    private Integer port;
    private List<String> vpcSecurityGroupIds = new ArrayList<>();
    private String vpcEndpointId;
    private String vpcId;
    private List<NetworkInterface> networkInterfaces = new ArrayList<>();

    public EndpointAccess() {
    }

    public EndpointAccess(EndpointAccess other) {
        this.endpointName = other.endpointName;
        this.clusterIdentifier = other.clusterIdentifier;
        this.region = other.region;
        this.resourceOwner = other.resourceOwner;
        this.subnetGroupName = other.subnetGroupName;
        this.endpointStatus = other.endpointStatus;
        this.endpointCreateTime = other.endpointCreateTime;
        this.address = other.address;
        this.port = other.port;
        this.vpcSecurityGroupIds = new ArrayList<>(other.vpcSecurityGroupIds);
        this.vpcEndpointId = other.vpcEndpointId;
        this.vpcId = other.vpcId;
        this.networkInterfaces = new ArrayList<>(other.networkInterfaces);
    }

    public String getEndpointName() {
        return endpointName;
    }

    public void setEndpointName(String endpointName) {
        this.endpointName = endpointName;
    }

    public String getClusterIdentifier() {
        return clusterIdentifier;
    }

    public void setClusterIdentifier(String clusterIdentifier) {
        this.clusterIdentifier = clusterIdentifier;
    }

    public String getRegion() {
        return region;
    }

    public void setRegion(String region) {
        this.region = region;
    }

    public String getResourceOwner() {
        return resourceOwner;
    }

    public void setResourceOwner(String resourceOwner) {
        this.resourceOwner = resourceOwner;
    }

    public String getSubnetGroupName() {
        return subnetGroupName;
    }

    public void setSubnetGroupName(String subnetGroupName) {
        this.subnetGroupName = subnetGroupName;
    }

    public String getEndpointStatus() {
        return endpointStatus;
    }

    public void setEndpointStatus(String endpointStatus) {
        this.endpointStatus = endpointStatus;
    }

    public Instant getEndpointCreateTime() {
        return endpointCreateTime;
    }

    public void setEndpointCreateTime(Instant endpointCreateTime) {
        this.endpointCreateTime = endpointCreateTime;
    }

    public String getAddress() {
        return address;
    }

    public void setAddress(String address) {
        this.address = address;
    }

    public Integer getPort() {
        return port;
    }

    public void setPort(Integer port) {
        this.port = port;
    }

    public List<String> getVpcSecurityGroupIds() {
        return vpcSecurityGroupIds;
    }

    public void setVpcSecurityGroupIds(List<String> vpcSecurityGroupIds) {
        this.vpcSecurityGroupIds = vpcSecurityGroupIds == null ? new ArrayList<>() : new ArrayList<>(vpcSecurityGroupIds);
    }

    public String getVpcEndpointId() {
        return vpcEndpointId;
    }

    public void setVpcEndpointId(String vpcEndpointId) {
        this.vpcEndpointId = vpcEndpointId;
    }

    public String getVpcId() {
        return vpcId;
    }

    public void setVpcId(String vpcId) {
        this.vpcId = vpcId;
    }

    public List<NetworkInterface> getNetworkInterfaces() {
        return networkInterfaces;
    }

    public void setNetworkInterfaces(List<NetworkInterface> networkInterfaces) {
        this.networkInterfaces = networkInterfaces == null ? new ArrayList<>() : new ArrayList<>(networkInterfaces);
    }

    /**
     * The network interface an endpoint reports in the subnet Redshift chose for it. The id is generated: EC2
     * has no such interface. {@code availabilityZone} is null when EC2 does not know the subnet.
     */
    @RegisterForReflection
    public record NetworkInterface(String networkInterfaceId, String subnetId, String availabilityZone) {
    }
}
