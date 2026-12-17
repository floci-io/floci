package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DiskInfo;
import software.amazon.awssdk.services.ec2.model.InstanceTypeInfo;
import software.amazon.awssdk.services.ec2.model.InstanceTypeOffering;
import software.amazon.awssdk.services.ec2.model.LocationType;
import software.amazon.awssdk.services.ec2.model.SpotPrice;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

@QuarkusTest
class Ec2R6gCatalogIntegrationTest {

    private static final List<String> MEMORY_OPTIMIZED_TYPES = List.of(
            "r5.large", "r6g.large", "r6g.xlarge", "r6gd.large", "r6gd.xlarge");

    @ParameterizedTest
    @CsvSource({
            "r6g.large, 2, 16384, 3, 10, 0",
            "r6g.xlarge, 4, 32768, 4, 15, 0",
            "r6gd.large, 2, 16384, 3, 10, 118",
            "r6gd.xlarge, 4, 32768, 4, 15, 237"
    })
    void describesMemoryOptimizedGravitonType(String name, int vcpus, long memoryMiB,
                                              int interfaces, int addresses, long storageGB) {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<InstanceTypeInfo> types = ec2.describeInstanceTypes(r -> r.instanceTypesWithStrings(name))
                    .instanceTypes();
            assertEquals(1, types.size());
            InstanceTypeInfo type = types.getFirst();
            assertEquals(name, type.instanceTypeAsString());
            assertEquals("AWS", type.processorInfo().manufacturer());
            assertThat(type.processorInfo().supportedArchitecturesAsStrings(), contains("arm64"));
            assertEquals(vcpus, type.vCpuInfo().defaultVCpus());
            assertEquals(memoryMiB, type.memoryInfo().sizeInMiB());
            assertEquals(interfaces, type.networkInfo().networkCards().getFirst().maximumNetworkInterfaces());
            assertEquals(addresses, type.networkInfo().ipv4AddressesPerInterface());
            assertFalse(type.networkInfo().encryptionInTransitSupported());
            assertEquals(storageGB > 0, type.instanceStorageSupported());
            if (storageGB > 0) {
                assertEquals(storageGB, type.instanceStorageInfo().totalSizeInGB());
                assertEquals("required", type.instanceStorageInfo().nvmeSupportAsString());
                assertThat(type.instanceStorageInfo().disks(), contains(DiskInfo.builder()
                        .count(1).sizeInGB(storageGB).type("ssd").build()));
            } else {
                assertNull(type.instanceStorageInfo());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Windows", "Windows (Amazon VPC)", "Linux/UNIX"})
    void spotHistoryListsOnlyTypesSupportingTheProduct(String product) {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<String> offered = ec2.describeSpotPriceHistory(r -> r.instanceTypesWithStrings(MEMORY_OPTIMIZED_TYPES)
                            .availabilityZone("eu-west-1a").productDescriptions(product))
                    .spotPriceHistory().stream().map(SpotPrice::instanceTypeAsString).toList();
            List<String> expected = product.equals("Linux/UNIX") ? MEMORY_OPTIMIZED_TYPES : List.of("r5.large");
            assertEquals(expected, offered);
        }
    }

    @Test
    void listsGravitonAndX86OfferingsAcrossAvailabilityZones() {
        List<String> zones = List.of("eu-west-1a", "eu-west-1b", "eu-west-1c");
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<InstanceTypeOffering> offerings = ec2.describeInstanceTypeOfferings(r -> r
                    .locationType(LocationType.AVAILABILITY_ZONE)
                    .filters(f -> f.name("instance-type").values(MEMORY_OPTIMIZED_TYPES),
                            f -> f.name("location").values(zones)))
                    .instanceTypeOfferings();
            List<InstanceTypeOffering> expected = MEMORY_OPTIMIZED_TYPES.stream().flatMap(name -> zones.stream()
                    .map(zone -> InstanceTypeOffering.builder().instanceType(name)
                            .locationType(LocationType.AVAILABILITY_ZONE).location(zone).build())).toList();
            assertThat(offerings, containsInAnyOrder(expected.toArray(InstanceTypeOffering[]::new)));
        }
    }
}
