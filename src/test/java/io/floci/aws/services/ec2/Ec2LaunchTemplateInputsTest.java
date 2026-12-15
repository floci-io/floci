package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.LaunchTemplateData;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a launch takes from its launch template is what RunInstances applies, and what its authorization reads, so
 * each rule here is the handler's.
 */
class Ec2LaunchTemplateInputsTest {

    private static LaunchTemplateData template() {
        LaunchTemplateData template = new LaunchTemplateData();
        template.setImageId("ami-template");
        template.setKeyName("kp-template");
        LaunchTemplateData.NetworkInterface primary = new LaunchTemplateData.NetworkInterface();
        primary.setDeviceIndex(0);
        primary.setSubnetId("subnet-template");
        primary.setGroups(new ArrayList<>(List.of("sg-template")));
        LaunchTemplateData.NetworkInterface secondary = new LaunchTemplateData.NetworkInterface();
        secondary.setDeviceIndex(1);
        secondary.setSubnetId("subnet-secondary");
        secondary.setNetworkInterfaceId("eni-secondary");
        template.setNetworkInterfaces(new ArrayList<>(List.of(primary, secondary)));
        LaunchTemplateData.Placement placement = new LaunchTemplateData.Placement();
        placement.setGroupName("pg-template");
        template.setPlacement(placement);
        LaunchTemplateData.CapacityReservationTarget target = new LaunchTemplateData.CapacityReservationTarget();
        target.setCapacityReservationResourceGroupArn("arn:aws:resource-groups:us-east-1:000000000000:group/crg");
        LaunchTemplateData.CapacityReservationSpecification capacity =
                new LaunchTemplateData.CapacityReservationSpecification();
        capacity.setCapacityReservationTarget(target);
        template.setCapacityReservationSpecification(capacity);
        return template;
    }

    private static MultivaluedMap<String, String> request(String... pairs) {
        MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            request.putSingle(pairs[i], pairs[i + 1]);
        }
        return request;
    }

    @Test
    void aLaunchGivingNothingTakesTheResourcesTheHandlerAppliesAndNoOthers() {
        LaunchTemplateData taken = Ec2LaunchTemplateInputs.taken(template(), request());
        assertEquals("ami-template", taken.getImageId());
        assertEquals("kp-template", taken.getKeyName());
        // The interfaces' groups are the launch's own groups, so they travel there and not on the interface.
        assertEquals(List.of("sg-template"), taken.getSecurityGroupIds());
        assertEquals(1, taken.getNetworkInterfaces().size());
        assertEquals("subnet-template", taken.primaryNetworkInterface().getSubnetId());
        assertTrue(taken.primaryNetworkInterface().getGroups().isEmpty());
        // A secondary interface and a placement group the launch does not apply are not taken.
        assertNull(taken.getPlacement());
        assertEquals("arn:aws:resource-groups:us-east-1:000000000000:group/crg", taken
                .getCapacityReservationSpecification().getCapacityReservationTarget()
                .getCapacityReservationResourceGroupArn());
    }

    @Test
    void aBlankValueOrAListNumberedPastOneIsNotTheRequestsOwn() {
        LaunchTemplateData taken = Ec2LaunchTemplateInputs.taken(template(),
                request("ImageId", "", "KeyName", " ", "SecurityGroupId.2", "sg-gap"));
        assertEquals("ami-template", taken.getImageId());
        assertEquals("kp-template", taken.getKeyName());
        assertEquals(List.of("sg-template"), taken.getSecurityGroupIds());
        // The SDK's own spelling of the list is not the wire name the handler reads.
        assertEquals(List.of("sg-template"), Ec2LaunchTemplateInputs.taken(template(),
                request("SecurityGroupIds.1", "sg-forged")).getSecurityGroupIds());
    }

    @Test
    void whatTheRequestGivesItselfIsNotTaken() {
        LaunchTemplateData taken = Ec2LaunchTemplateInputs.taken(template(), request("ImageId", "ami-own",
                "KeyName", "kp-own", "SecurityGroupId.1", "sg-own",
                "CapacityReservationSpecification.CapacityReservationPreference", "none"));
        assertNull(taken.getImageId());
        assertNull(taken.getKeyName());
        assertTrue(taken.getSecurityGroupIds().isEmpty());
        assertNull(taken.getCapacityReservationSpecification());
        // The primary interface still places the launch; its groups were never taken.
        assertEquals("subnet-template", taken.primaryNetworkInterface().getSubnetId());
    }

    @Test
    void anInterfaceOfTheRequestsReplacesTheTemplatesButOnlyThePrimaryGivesGroups() {
        // A secondary interface of the request's, with no groups: the template's interfaces do not place the launch,
        // and its groups are still the launch's.
        LaunchTemplateData secondary = Ec2LaunchTemplateInputs.taken(template(),
                request("NetworkInterface.1.DeviceIndex", "1", "NetworkInterface.1.SubnetId", "subnet-own",
                        "NetworkInterface.1.SecurityGroupId.1", "sg-secondary"));
        assertTrue(secondary.getNetworkInterfaces().isEmpty());
        assertEquals(List.of("sg-template"), secondary.getSecurityGroupIds());
        // A primary interface of the request's with its groups gives the launch those.
        LaunchTemplateData primary = Ec2LaunchTemplateInputs.taken(template(),
                request("NetworkInterface.1.DeviceIndex", "00", "NetworkInterface.1.SecurityGroupId.1", "sg-own"));
        assertTrue(primary.getNetworkInterfaces().isEmpty());
        assertTrue(primary.getSecurityGroupIds().isEmpty());
    }

    @Test
    void aLaunchOntoAnExistingInterfaceTakesNoGroupsNorSubnetFromTheTemplate() {
        // The request's existing interface brings its own groups.
        LaunchTemplateData requested = Ec2LaunchTemplateInputs.taken(template(),
                request("NetworkInterface.1.DeviceIndex", "0", "NetworkInterface.1.NetworkInterfaceId", "eni-own"));
        assertTrue(requested.getSecurityGroupIds().isEmpty());
        assertTrue(requested.getNetworkInterfaces().isEmpty());
        // So does the template's, and its subnet is the interface's, not the one the template names beside it.
        LaunchTemplateData template = template();
        template.primaryNetworkInterface().setNetworkInterfaceId("eni-template");
        LaunchTemplateData taken = Ec2LaunchTemplateInputs.taken(template, request());
        assertTrue(taken.getSecurityGroupIds().isEmpty());
        assertEquals("eni-template", taken.primaryNetworkInterface().getNetworkInterfaceId());
        assertNull(taken.primaryNetworkInterface().getSubnetId());
    }
}
