package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.AvailabilityZone;
import software.amazon.awssdk.services.ec2.model.InstanceTypeInfo;
import software.amazon.awssdk.services.ec2.model.InstanceTypeOffering;
import software.amazon.awssdk.services.ec2.model.LocationType;

import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Shared checks for the instance type catalog tests: the described spec, and an offering in every us-west-2 zone. */
final class Ec2CatalogAssertions {

    private Ec2CatalogAssertions() {
    }

    static InstanceTypeInfo assertDescribedAndOfferedInEveryUsWest2Zone(String type, int vcpus, long mib,
            String maker, int interfaces, int ipv4PerInterface) {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_WEST_2)) {
            InstanceTypeInfo info = ec2.describeInstanceTypes(r -> r.instanceTypesWithStrings(type))
                    .instanceTypes().getFirst();
            assertEquals(vcpus, info.vCpuInfo().defaultVCpus());
            assertEquals(mib, info.memoryInfo().sizeInMiB());
            assertEquals(maker, info.processorInfo().manufacturer());
            assertEquals(interfaces, info.networkInfo().networkCards().getFirst().maximumNetworkInterfaces());
            assertEquals(ipv4PerInterface, info.networkInfo().ipv4AddressesPerInterface());

            Set<String> zones = ec2.describeAvailabilityZones().availabilityZones().stream()
                    .map(AvailabilityZone::zoneName).collect(Collectors.toSet());
            Set<String> offered = locations(ec2, LocationType.AVAILABILITY_ZONE, type, zones);
            assertEquals(zones, offered);
            return info;
        }
    }

    /** The locations of the given type that offer the instance type, out of the candidate locations. */
    static Set<String> locations(Ec2Client ec2, LocationType locationType, String instanceType,
            Set<String> candidates) {
        return ec2.describeInstanceTypeOfferings(r -> r.locationType(locationType).filters(
                        f -> f.name("instance-type").values(instanceType),
                        f -> f.name("location").values(candidates)))
                .instanceTypeOfferings().stream().map(InstanceTypeOffering::location)
                .collect(Collectors.toSet());
    }
}
