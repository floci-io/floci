package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class NetworkInterface {

    private String networkInterfaceId;
    private String subnetId;
    private String vpcId;
    private String description;
    private String ownerId;
    private String status = "in-use";
    private String macAddress;
    private String privateIpAddress;
    private String privateDnsName;
    private boolean sourceDestCheck = true;
    private String availabilityZone;
    private String interfaceType = "interface";
    /**
     * Whether AWS itself manages this interface, rather than the account it is billed to.
     * False for anything a customer created; true for the service-owned interfaces AWS
     * creates on the customer's behalf, of which an interface VPC endpoint's is one.
     */
    private boolean requesterManaged;
    /**
     * The alias or account of the principal that created the interface, for a
     * requester-managed one. Left null rather than filled with a plausible-looking id:
     * real AWS reports an internal service account here, which floci cannot know, and an
     * invented twelve-digit account would be a wrong answer rather than a missing one.
     */
    private String requesterId;
    private List<GroupIdentifier> groups = new ArrayList<>();
    private NetworkInterfaceAttachment attachment;
    private List<Tag> tagSet = new ArrayList<>();
    private List<NetworkInterfacePrivateIpAddress> privateIpAddresses = new ArrayList<>();
    private List<String> ipv6Addresses = new ArrayList<>();
    private List<String> ipv4Prefixes = new ArrayList<>();
    /** The permissions this interface's owner has granted other accounts over it. */
    private List<NetworkInterfacePermission> permissions = new ArrayList<>();

    public NetworkInterface() {}

    public String getNetworkInterfaceId() { return networkInterfaceId; }
    public void setNetworkInterfaceId(String networkInterfaceId) { this.networkInterfaceId = networkInterfaceId; }

    public String getSubnetId() { return subnetId; }
    public void setSubnetId(String subnetId) { this.subnetId = subnetId; }

    public String getVpcId() { return vpcId; }
    public void setVpcId(String vpcId) { this.vpcId = vpcId; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public String getOwnerId() { return ownerId; }
    public void setOwnerId(String ownerId) { this.ownerId = ownerId; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getMacAddress() { return macAddress; }
    public void setMacAddress(String macAddress) { this.macAddress = macAddress; }

    public String getPrivateIpAddress() { return privateIpAddress; }
    public void setPrivateIpAddress(String privateIpAddress) { this.privateIpAddress = privateIpAddress; }

    public String getPrivateDnsName() { return privateDnsName; }
    public void setPrivateDnsName(String privateDnsName) { this.privateDnsName = privateDnsName; }

    public boolean isSourceDestCheck() { return sourceDestCheck; }
    public void setSourceDestCheck(boolean sourceDestCheck) { this.sourceDestCheck = sourceDestCheck; }

    public List<GroupIdentifier> getGroups() { return groups; }
    public void setGroups(List<GroupIdentifier> groups) { this.groups = groups; }

    public String getAvailabilityZone() { return availabilityZone; }
    public void setAvailabilityZone(String availabilityZone) { this.availabilityZone = availabilityZone; }

    public String getInterfaceType() { return interfaceType; }
    public void setInterfaceType(String interfaceType) { this.interfaceType = interfaceType; }

    public boolean isRequesterManaged() { return requesterManaged; }
    public void setRequesterManaged(boolean requesterManaged) { this.requesterManaged = requesterManaged; }

    public String getRequesterId() { return requesterId; }
    public void setRequesterId(String requesterId) { this.requesterId = requesterId; }

    public NetworkInterfaceAttachment getAttachment() { return attachment; }
    public void setAttachment(NetworkInterfaceAttachment attachment) { this.attachment = attachment; }

    public List<Tag> getTagSet() { return tagSet; }
    public void setTagSet(List<Tag> tagSet) { this.tagSet = tagSet; }

    public List<NetworkInterfacePrivateIpAddress> getPrivateIpAddresses() { return privateIpAddresses; }
    public List<String> getIpv6Addresses() { return ipv6Addresses; }
    public void setIpv6Addresses(List<String> ipv6Addresses) { this.ipv6Addresses = ipv6Addresses; }

    public List<String> getIpv4Prefixes() { return ipv4Prefixes; }
    public void setIpv4Prefixes(List<String> ipv4Prefixes) { this.ipv4Prefixes = ipv4Prefixes; }
    public void setPrivateIpAddresses(List<NetworkInterfacePrivateIpAddress> privateIpAddresses) { this.privateIpAddresses = privateIpAddresses; }

    public List<NetworkInterfacePermission> getPermissions() { return permissions; }
    public void setPermissions(List<NetworkInterfacePermission> permissions) { this.permissions = permissions; }

    /**
     * A copy with lists of its own, so a change to the copy's fields or lists does not reach this interface. The
     * attachment is the same object: a change to the copy's attachment sets a new one.
     */
    public NetworkInterface copy() {
        NetworkInterface copy = new NetworkInterface();
        copy.networkInterfaceId = networkInterfaceId;
        copy.subnetId = subnetId;
        copy.vpcId = vpcId;
        copy.description = description;
        copy.ownerId = ownerId;
        copy.status = status;
        copy.macAddress = macAddress;
        copy.privateIpAddress = privateIpAddress;
        copy.privateDnsName = privateDnsName;
        copy.sourceDestCheck = sourceDestCheck;
        copy.availabilityZone = availabilityZone;
        copy.interfaceType = interfaceType;
        copy.requesterManaged = requesterManaged;
        copy.requesterId = requesterId;
        copy.groups = listCopy(groups);
        copy.attachment = attachment;
        copy.tagSet = listCopy(tagSet);
        copy.privateIpAddresses = listCopy(privateIpAddresses);
        copy.ipv6Addresses = listCopy(ipv6Addresses);
        copy.ipv4Prefixes = listCopy(ipv4Prefixes);
        copy.permissions = listCopy(permissions);
        return copy;
    }

    private static <T> List<T> listCopy(List<T> list) {
        return list == null ? null : new ArrayList<>(list);
    }
}
