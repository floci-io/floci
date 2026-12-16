package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfaceAttachment;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.testing.Ec2ServiceFixtures;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A network interface attached or detached changes what the routes of its VPC go through, with no route table
 * changing: EC2 tells its route table listeners ({@link VpcRouteTableListener#onVpcTargetsChanged}), so the relays
 * of load balancer nodes and RDS endpoints follow.
 */
class Ec2VpcTargetsChangedTest {

    private static final String REGION = "us-east-1";

    @Test
    void anInterfaceAttachedOrDetachedTellsTheListeners() {
        Ec2Service service = Ec2ServiceFixtures.mockModeService();
        List<String> changed = new ArrayList<>();
        service.addRouteTableListener(new VpcRouteTableListener() {
            @Override
            public void onRouteTableUpdated(String region, RouteTable routeTable) {
            }

            @Override
            public void onVpcTargetsChanged(String accountId, String region, String vpcId) {
                changed.add(accountId + " " + region + " " + vpcId);
            }
        });
        String vpc = service.createVpc(REGION, "10.150.0.0/16", false).getVpcId();
        String subnet = service.createSubnet(REGION, vpc, "10.150.1.0/24", REGION + "a").getSubnetId();
        NetworkInterface eni = service.createNetworkInterface(REGION, subnet, null, "10.150.1.10", List.of(),
                List.of(), List.of());
        Instance instance = service.runInstances(REGION, "ami-1234567890abcdef0", "t3.micro", 1, 1, null, List.of(),
                subnet, null, List.of(), null, null, null).getInstances().getFirst();
        instance.setState(InstanceState.running());

        NetworkInterfaceAttachment attachment = service.attachNetworkInterface(REGION, eni.getNetworkInterfaceId(),
                instance.getInstanceId(), 1);
        String notice = Ec2ServiceFixtures.ACCOUNT + " " + REGION + " " + vpc;
        assertEquals(List.of(notice), changed);

        service.detachNetworkInterface(REGION, attachment.getAttachmentId(), false);

        assertEquals(List.of(notice, notice), changed);
    }
}
