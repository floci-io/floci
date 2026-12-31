package io.floci.aws.services.efs;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** An EC2 service for the EFS tests that holds every subnet asked for, each in a zone of its own. */
final class EfsTestSubnets {

    private static final List<String> ZONE_LETTERS = List.of("a", "b", "c", "d", "e", "f");

    private EfsTestSubnets() {
    }

    /** Every subnet is in vpc-0a1b2c3d; the first one asked for is in the first zone of the region, the next in the next. */
    static Ec2Service ec2WithEverySubnet(String region) {
        Map<String, Integer> zoneOf = new ConcurrentHashMap<>();
        Ec2Service ec2 = Mockito.mock(Ec2Service.class);
        Mockito.when(ec2.requireSubnet(Mockito.anyString(), Mockito.anyString())).thenAnswer(call -> {
            String subnetId = call.getArgument(1);
            int zone = zoneOf.computeIfAbsent(subnetId, id -> zoneOf.size()) % ZONE_LETTERS.size();
            Subnet subnet = new Subnet();
            subnet.setSubnetId(subnetId);
            subnet.setVpcId("vpc-0a1b2c3d");
            subnet.setAvailabilityZone(region + ZONE_LETTERS.get(zone));
            subnet.setAvailabilityZoneId("use1-az" + (zone + 1));
            return subnet;
        });
        return ec2;
    }
}
