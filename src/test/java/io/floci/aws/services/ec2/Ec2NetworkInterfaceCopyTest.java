package io.floci.aws.services.ec2;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfaceAttachment;
import io.floci.aws.services.ec2.model.NetworkInterfacePermission;
import io.floci.aws.services.ec2.model.NetworkInterfacePrivateIpAddress;
import io.floci.aws.services.ec2.model.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class Ec2NetworkInterfaceCopyTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Every property the interface serializes is filled with something other than its starting value, so the copy is
     * compared on each: a property added later fails this test until it is filled here, and then until it is copied.
     */
    @Test
    void aCopyKeepsEveryPropertyWithListsOfItsOwn() {
        NetworkInterface original = filled();
        JsonNode fresh = MAPPER.valueToTree(new NetworkInterface());
        JsonNode held = MAPPER.valueToTree(original);
        held.fieldNames().forEachRemaining(name -> assertNotEquals(fresh.get(name), held.get(name), name));

        NetworkInterface copy = original.copy();
        assertEquals(held, MAPPER.valueToTree(copy));
        assertNotSame(original.getGroups(), copy.getGroups());
        assertNotSame(original.getTagSet(), copy.getTagSet());
        assertNotSame(original.getPrivateIpAddresses(), copy.getPrivateIpAddresses());
        assertNotSame(original.getIpv6Addresses(), copy.getIpv6Addresses());
        assertNotSame(original.getIpv4Prefixes(), copy.getIpv4Prefixes());
        assertNotSame(original.getPermissions(), copy.getPermissions());
        assertSame(original.getAttachment(), copy.getAttachment());
    }

    @Test
    void aCopyKeepsAMissingList() {
        NetworkInterface original = new NetworkInterface();
        original.setIpv6Addresses(null);
        assertNull(original.copy().getIpv6Addresses());
    }

    private static NetworkInterface filled() {
        NetworkInterface ni = new NetworkInterface();
        ni.setNetworkInterfaceId("eni-0copy");
        ni.setSubnetId("subnet-0copy");
        ni.setVpcId("vpc-0copy");
        ni.setDescription("copied");
        ni.setOwnerId("111122223333");
        ni.setStatus("available");
        ni.setMacAddress("02:00:00:00:00:01");
        ni.setPrivateIpAddress("10.0.0.10");
        ni.setPrivateDnsName("ip-10-0-0-10.ec2.internal");
        ni.setSourceDestCheck(false);
        ni.setAvailabilityZone("us-east-1b");
        ni.setInterfaceType("vpc_endpoint");
        ni.setRequesterManaged(true);
        ni.setRequesterId("amazon-elb");
        ni.setGroups(new ArrayList<>(List.of(new GroupIdentifier("sg-0copy", "copied"))));
        NetworkInterfaceAttachment attachment = new NetworkInterfaceAttachment();
        attachment.setAttachmentId("eni-attach-0copy");
        ni.setAttachment(attachment);
        ni.setTagSet(new ArrayList<>(List.of(new Tag("Name", "copied"))));
        NetworkInterfacePrivateIpAddress address = new NetworkInterfacePrivateIpAddress();
        address.setPrivateIpAddress("10.0.0.10");
        ni.setPrivateIpAddresses(new ArrayList<>(List.of(address)));
        ni.setIpv6Addresses(new ArrayList<>(List.of("2001:db8::10")));
        ni.setIpv4Prefixes(new ArrayList<>(List.of("10.0.1.0/28")));
        ni.setPermissions(new ArrayList<>(List.of(new NetworkInterfacePermission("eni-perm-0copy", "eni-0copy",
                "444455556666", "INSTANCE-ATTACH", "granted"))));
        return ni;
    }
}
