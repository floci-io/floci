package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.InstanceTypeInfo;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class Ec2InstanceTypeCapabilityFilterIntegrationTest {

    private static final String IPV4_CAPACITY = "network-info.ipv4-addresses-per-interface";
    private static final String MAX_NETWORK_CARDS = "network-info.maximum-network-cards";
    private static final String MAX_NETWORK_INTERFACES = "network-info.maximum-network-interfaces";
    private static final String TRANSIT_ENCRYPTION = "network-info.encryption-in-transit-supported";

    @Test
    void selectsBurstableTypesAcrossTheCatalog() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<InstanceTypeInfo> types = ec2.describeInstanceTypes(r -> r
                    .filters(f -> f.name("burstable-performance-supported").values("true"))).instanceTypes();

            assertThat(types.stream().map(InstanceTypeInfo::instanceTypeAsString).toList(), hasItem("t3.small"));
            assertTrue(types.stream().allMatch(InstanceTypeInfo::burstablePerformanceSupported));
        }
    }

    @Test
    void selectsPreviousGenerationWithinTheRequestedTypes() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<String> names = ec2.describeInstanceTypes(r -> r.instanceTypesWithStrings("c4.large", "c5.large")
                            .filters(f -> f.name("current-generation").values("false")))
                    .instanceTypes().stream().map(InstanceTypeInfo::instanceTypeAsString).toList();

            assertThat(names, contains("c4.large"));
        }
    }

    @Test
    void selectsTypesThatMatchBothCapabilityFilters() {
        Filter current = Filter.builder().name("current-generation").values("true").build();
        Filter nonBurstable = Filter.builder().name("burstable-performance-supported").values("false").build();
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<String> names = ec2.describeInstanceTypes(r -> r
                            .instanceTypesWithStrings("c4.large", "c5.large", "t3.small").filters(current, nonBurstable))
                    .instanceTypes().stream().map(InstanceTypeInfo::instanceTypeAsString).toList();

            assertThat(names, contains("c5.large"));
        }
    }

    @Test
    void intersectsRepeatedGenerationFilters() {
        Filter current = Filter.builder().name("current-generation").values("true").build();
        Filter previous = Filter.builder().name("current-generation").values("false").build();
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            assertTrue(ec2.describeInstanceTypes(r -> r.filters(current, previous)).instanceTypes().isEmpty());
        }
    }

    @Test
    void selectsByAdvertisedIpv4CapacityAcrossTheCatalog() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<InstanceTypeInfo> types = ec2.describeInstanceTypes(r -> r
                    .filters(f -> f.name(IPV4_CAPACITY).values("10"))).instanceTypes();

            assertThat(types.stream().map(InstanceTypeInfo::instanceTypeAsString).toList(), hasItem("r6g.large"));
            assertTrue(types.stream().allMatch(type -> type.networkInfo().ipv4AddressesPerInterface() == 10));
        }
    }

    @ParameterizedTest
    @CsvSource({"true, i4i.large", "false, r6g.large"})
    void filtersExplicitTypesByTransitEncryption(String supported, String expected) {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<String> names = ec2.describeInstanceTypes(r -> r.instanceTypesWithStrings("i4i.large", "r6g.large")
                            .filters(f -> f.name(TRANSIT_ENCRYPTION).values(supported)))
                    .instanceTypes().stream().map(InstanceTypeInfo::instanceTypeAsString).toList();

            assertThat(names, contains(expected));
        }
    }

    @Test
    void selectsEncryptedTypesWithEitherRequestedIpv4Capacity() {
        Filter capacity = Filter.builder().name(IPV4_CAPACITY).values("10", "15").build();
        Filter encrypted = Filter.builder().name(TRANSIT_ENCRYPTION).values("true").build();
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<String> names = ec2.describeInstanceTypes(r -> r
                            .instanceTypesWithStrings("i4i.large", "c8gn.2xlarge", "r6g.large", "c8gn.12xlarge")
                            .filters(capacity, encrypted))
                    .instanceTypes().stream().map(InstanceTypeInfo::instanceTypeAsString).toList();

            assertThat(names, containsInAnyOrder("i4i.large", "c8gn.2xlarge"));
        }
    }

    @ParameterizedTest
    @CsvSource({"r6g.large, 1, 3", "c8gn.48xlarge, 2, 24", "p4d.24xlarge, 4, 60"})
    void reportsNetworkCardAndInterfaceLimits(String instanceType, int cards, int interfaces) {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            InstanceTypeInfo type = ec2.describeInstanceTypes(r -> r.instanceTypesWithStrings(instanceType))
                    .instanceTypes().getFirst();

            assertEquals(cards, type.networkInfo().maximumNetworkCards());
            assertEquals(interfaces, type.networkInfo().maximumNetworkInterfaces());
        }
    }

    @Test
    void selectsTypesWithEitherRequestedNetworkCardCount() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<String> names = ec2.describeInstanceTypes(r -> r
                            .instanceTypesWithStrings("r6g.large", "c8gn.48xlarge", "p4d.24xlarge")
                            .filters(f -> f.name(MAX_NETWORK_CARDS).values("2", "4")))
                    .instanceTypes().stream().map(InstanceTypeInfo::instanceTypeAsString).toList();

            assertThat(names, containsInAnyOrder("c8gn.48xlarge", "p4d.24xlarge"));
        }
    }

    @Test
    void filtersByInterfaceCapacityAcrossAllCards() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<String> names = ec2.describeInstanceTypes(r -> r
                            .instanceTypesWithStrings("m5.24xlarge", "c8gn.48xlarge", "p4d.24xlarge")
                            .filters(f -> f.name(MAX_NETWORK_INTERFACES).values("15", "24")))
                    .instanceTypes().stream().map(InstanceTypeInfo::instanceTypeAsString).toList();

            assertThat(names, containsInAnyOrder("m5.24xlarge", "c8gn.48xlarge"));
        }
    }

    @Test
    void intersectsNetworkCardAndInterfaceLimits() {
        Filter cards = Filter.builder().name(MAX_NETWORK_CARDS).values("2", "4").build();
        Filter interfaces = Filter.builder().name(MAX_NETWORK_INTERFACES).values("15", "24").build();
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<String> names = ec2.describeInstanceTypes(r -> r
                            .instanceTypesWithStrings("m5.24xlarge", "c8gn.48xlarge", "p4d.24xlarge")
                            .filters(cards, interfaces))
                    .instanceTypes().stream().map(InstanceTypeInfo::instanceTypeAsString).toList();

            assertThat(names, contains("c8gn.48xlarge"));
        }
    }

    @Test
    void intersectsRepeatedIpv4CapacityFilters() {
        Filter ten = Filter.builder().name(IPV4_CAPACITY).values("10").build();
        Filter fifteen = Filter.builder().name(IPV4_CAPACITY).values("15").build();
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            assertTrue(ec2.describeInstanceTypes(r -> r.filters(ten, fifteen)).instanceTypes().isEmpty());
        }
    }
}
