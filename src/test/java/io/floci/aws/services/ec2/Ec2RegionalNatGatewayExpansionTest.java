package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Address;
import io.floci.aws.services.ec2.model.NatGateway;
import io.floci.aws.services.ec2.model.NatGatewayAddress;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.Ec2ServiceFixtures.ACCOUNT;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** What a DescribeNatGateways sees that runs while a new subnet adds a zone to an automatic regional gateway. */
class Ec2RegionalNatGatewayExpansionTest {

    private static final String REGION = "us-east-1";

    @Test
    void aGatewaysAddressListIsReplacedAndNeverChangedWhileItGainsAZone() {
        ObservedAddresses store = new ObservedAddresses();
        Ec2Service service = mockModeService(new InMemoryStorageFactory(ACCOUNT)
                .withStore("ec2-addresses.json", store));
        String vpcId = service.createVpc(REGION, "10.97.0.0/16", false).getVpcId();
        service.attachInternetGateway(REGION, service.createInternetGateway(REGION).getInternetGatewayId(), vpcId);
        service.createSubnet(REGION, vpcId, "10.97.1.0/24", REGION + "a");
        String natGatewayId = service.createRegionalNatGateway(REGION, vpcId, List.of(), List.of(), null, false)
                .getNatGatewayId();

        // Each write of an Elastic IP is a moment in the expansion at which a describe can start to read the list.
        List<List<NatGatewayAddress>> read = new ArrayList<>();
        List<List<NatGatewayAddress>> asRead = new ArrayList<>();
        store.onPut = () -> {
            List<NatGatewayAddress> addresses = gateway(service, natGatewayId).getNatGatewayAddresses();
            read.add(addresses);
            asRead.add(List.copyOf(addresses));
        };
        service.createSubnet(REGION, vpcId, "10.97.2.0/24", REGION + "b");
        store.onPut = () -> { };

        assertFalse(read.isEmpty());
        assertEquals(asRead, read);
        assertEquals(List.of(REGION + "a", REGION + "b"), gateway(service, natGatewayId).getNatGatewayAddresses()
                .stream().map(NatGatewayAddress::getAvailabilityZone).toList());
    }

    private static NatGateway gateway(Ec2Service service, String natGatewayId) {
        return service.describeNatGateways(REGION, List.of(natGatewayId), Map.of()).getFirst();
    }

    private static final class ObservedAddresses extends InMemoryStorage<String, Address> {

        private Runnable onPut = () -> { };

        @Override
        public void put(String key, Address address) {
            super.put(key, address);
            onPut.run();
        }
    }
}
