package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.InstanceNetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfacePrivateIpAddress;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcCidrBlockAssociation;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class Ec2NetworkMetadataTest {
    @Test
    void ipv6FieldsArePresentOnlyWhenTheInterfaceHasValues() {
        InstanceNetworkInterface attached = new InstanceNetworkInterface();
        attached.setIpv6Addresses(List.of("2001:db8:1::10", "2001:db8:1::11"));
        attached.setSubnetIpv6CidrBlocks(List.of("2001:db8:1::/64"));
        attached.setVpcIpv6CidrBlocks(List.of("2001:db8::/56"));
        Map<String, String> fields = Ec2NetworkMetadata.fields(attached, null, null, null);
        assertEquals("2001:db8:1::10\n2001:db8:1::11", fields.get("ipv6s"));
        assertEquals("2001:db8:1::/64", fields.get("subnet-ipv6-cidr-blocks"));
        assertEquals("2001:db8::/56", fields.get("vpc-ipv6-cidr-blocks"));

        Map<String, String> ipv4Only = Ec2NetworkMetadata.fields(new InstanceNetworkInterface(), null, null, null);
        assertFalse(ipv4Only.containsKey("ipv6s"));
        assertFalse(ipv4Only.containsKey("subnet-ipv6-cidr-blocks"));
        assertFalse(ipv4Only.containsKey("vpc-ipv6-cidr-blocks"));
    }

    @Test
    void storedAddressesAndGroupsOverrideTheAttachmentSnapshot() {
        InstanceNetworkInterface attached = new InstanceNetworkInterface();
        attached.setPrivateIpAddress("10.0.0.10");
        attached.setGroups(List.of(new GroupIdentifier("sg-old", "old")));
        NetworkInterface stored = new NetworkInterface();
        stored.setPrivateIpAddress("10.0.0.10");
        NetworkInterfacePrivateIpAddress primary = new NetworkInterfacePrivateIpAddress();
        primary.setPrivateIpAddress("10.0.0.10");
        NetworkInterfacePrivateIpAddress secondary = new NetworkInterfacePrivateIpAddress();
        secondary.setPrivateIpAddress("10.0.0.11");
        stored.setPrivateIpAddresses(List.of(primary, secondary));
        stored.setGroups(List.of(new GroupIdentifier("sg-new", "new")));
        Map<String, String> fields = Ec2NetworkMetadata.fields(attached, stored, null, null);
        assertEquals("10.0.0.10\n10.0.0.11", fields.get("local-ipv4s"));
        assertEquals("sg-new", fields.get("security-group-ids"));
        assertEquals("new", fields.get("security-groups"));
        assertFalse(fields.containsKey("local-hostname"));
    }

    @Test
    void cidrListIncludesOnlyAssociatedCidrsWithoutDuplicatingThePrimary() {
        Vpc vpc = new Vpc();
        vpc.setCidrBlock("10.0.0.0/16");
        VpcCidrBlockAssociation removed = new VpcCidrBlockAssociation("removed", "10.2.0.0/16");
        removed.setCidrBlockState("disassociated");
        vpc.setCidrBlockAssociationSet(List.of(new VpcCidrBlockAssociation("primary", "10.0.0.0/16"),
                new VpcCidrBlockAssociation("secondary", "10.1.0.0/16"), removed));
        Map<String, String> fields = Ec2NetworkMetadata.fields(new InstanceNetworkInterface(), null, null, vpc);
        assertEquals("10.0.0.0/16", fields.get("vpc-ipv4-cidr-block"));
        assertEquals("10.0.0.0/16\n10.1.0.0/16", fields.get("vpc-ipv4-cidr-blocks"));
        assertFalse(fields.containsKey("subnet-ipv4-cidr-block"));
        assertFalse(fields.containsKey("local-ipv4s"));
        assertFalse(fields.containsKey("ipv4-prefix"));
    }
}
