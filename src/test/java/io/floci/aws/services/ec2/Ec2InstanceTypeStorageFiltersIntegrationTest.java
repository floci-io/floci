package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DiskInfo;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.InstanceTypeInfo;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class Ec2InstanceTypeStorageFiltersIntegrationTest {

    private static final List<String> TYPES = List.of("r6g.large", "r6gd.xlarge", "m5d.large");

    @ParameterizedTest
    @CsvSource({
            "instance-storage-supported, false, r6g.large",
            "instance-storage-info.total-size-in-gb, 237, r6gd.xlarge",
            "instance-storage-info.total-size-in-gb, 75, m5d.large"
    })
    void filtersNamedTypesByTheirStorage(String name, String value, String expectedType) {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<String> types = ec2.describeInstanceTypes(r -> r.instanceTypesWithStrings(TYPES)
                            .filters(f -> f.name(name).values(value)))
                    .instanceTypes().stream().map(InstanceTypeInfo::instanceTypeAsString).toList();
            assertEquals(List.of(expectedType), types);
        }
    }

    @Test
    void intersectsRepeatedSizeFiltersWhenSearchingTheCatalog() {
        String name = "instance-storage-info.total-size-in-gb";
        Filter sizes = Filter.builder().name(name).values("237", "118").build();
        Filter smaller = Filter.builder().name(name).values("118", "75").build();
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<InstanceTypeInfo> types = ec2.describeInstanceTypes(r -> r.filters(sizes, smaller)).instanceTypes();
            assertTrue(types.stream().anyMatch(type -> type.instanceTypeAsString().equals("r6gd.large")));
            for (InstanceTypeInfo type : types) {
                assertTrue(type.instanceStorageSupported(), type.instanceTypeAsString());
                assertEquals(118L, type.instanceStorageInfo().totalSizeInGB(), type.instanceTypeAsString());
            }
        }
    }

    @Test
    void ebsOnlyTypeHasNoInstanceStoreSize() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<InstanceTypeInfo> types = ec2.describeInstanceTypes(r -> r.instanceTypesWithStrings("r6g.large")
                    .filters(f -> f.name("instance-storage-info.total-size-in-gb").values("0"))).instanceTypes();
            assertEquals(List.of(), types);
        }
    }

    @ParameterizedTest
    @CsvSource({
            "instance-storage-info.disk.count, 2, m5d.4xlarge",
            "instance-storage-info.disk.size-in-gb, 1000, p4d.24xlarge"
    })
    void selectsNamedTypesByDiskCountOrIndividualCapacity(String name, String value, String expected) {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<String> matches = ec2.describeInstanceTypes(r -> r
                            .instanceTypesWithStrings("r6g.large", "m5d.4xlarge", "p4d.24xlarge")
                            .filters(f -> f.name(name).values(value)))
                    .instanceTypes().stream().map(InstanceTypeInfo::instanceTypeAsString).toList();
            assertEquals(List.of(expected), matches);
        }
    }

    @Test
    void diskTypeMatchesLocalMediaAcrossTheCatalog() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<InstanceTypeInfo> types = ec2.describeInstanceTypes(r -> r
                    .filters(f -> f.name("instance-storage-info.disk.type").values("ssd"))).instanceTypes();
            assertTrue(types.stream().anyMatch(type -> type.instanceTypeAsString().equals("i4i.large")));
            for (InstanceTypeInfo type : types) {
                assertTrue(type.instanceStorageSupported(), type.instanceTypeAsString());
                assertTrue(type.instanceStorageInfo().disks().stream().anyMatch(disk -> "ssd".equals(disk.typeAsString())),
                        type.instanceTypeAsString());
            }
            assertTrue(ec2.describeInstanceTypes(r -> r.instanceTypesWithStrings("i4i.large", "r6g.large")
                    .filters(f -> f.name("instance-storage-info.disk.type").values("hdd"))).instanceTypes().isEmpty());
        }
    }

    @Test
    void diskFilterWithoutValuesKeepsEbsOnlyTypes() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<String> matches = ec2.describeInstanceTypes(r -> r.instanceTypesWithStrings("r6g.large")
                            .filters(f -> f.name("instance-storage-info.disk.type")))
                    .instanceTypes().stream().map(InstanceTypeInfo::instanceTypeAsString).toList();
            assertEquals(List.of("r6g.large"), matches);
        }
    }

    @Test
    void repeatedDiskSizeFiltersIntersectTheirValueLists() {
        String name = "instance-storage-info.disk.size-in-gb";
        Filter first = Filter.builder().name(name).values("75", "300").build();
        Filter second = Filter.builder().name(name).values("300", "1000").build();
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<String> matches = ec2.describeInstanceTypes(r -> r
                            .instanceTypesWithStrings("m5d.large", "m5d.4xlarge", "p4d.24xlarge")
                            .filters(first, second))
                    .instanceTypes().stream().map(InstanceTypeInfo::instanceTypeAsString).toList();
            assertEquals(List.of("m5d.4xlarge"), matches);
        }
    }

    @Test
    void nvmeFilterReturnsLocalStorageTypesAndReportsTheirSupport() {
        Filter nvme = Filter.builder().name("instance-storage-info.nvme-support").values("required").build();
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<InstanceTypeInfo> matches = ec2.describeInstanceTypes(r -> r
                    .instanceTypesWithStrings("r6g.large", "m5d.large", "i3.large", "p4d.24xlarge")
                    .filters(nvme)).instanceTypes();
            assertEquals(List.of("i3.large", "m5d.large", "p4d.24xlarge"),
                    matches.stream().map(InstanceTypeInfo::instanceTypeAsString).sorted().toList());
            for (InstanceTypeInfo type : matches) {
                assertEquals("required", type.instanceStorageInfo().nvmeSupportAsString(), type.instanceTypeAsString());
            }
        }
    }

    @Test
    void repeatedNvmeFiltersRequireAMatchInEachValueList() {
        String name = "instance-storage-info.nvme-support";
        Filter either = Filter.builder().name(name).values("supported", "required").build();
        Filter unsupported = Filter.builder().name(name).values("unsupported").build();
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<String> types = List.of("r6gd.xlarge", "r6g.large");
            List<InstanceTypeInfo> matches = ec2.describeInstanceTypes(r -> r.instanceTypesWithStrings(types)
                    .filters(either)).instanceTypes();
            assertEquals(List.of("r6gd.xlarge"), matches.stream().map(InstanceTypeInfo::instanceTypeAsString).toList());
            assertTrue(ec2.describeInstanceTypes(r -> r.instanceTypesWithStrings(types)
                    .filters(either, unsupported)).instanceTypes().isEmpty());
        }
    }

    @Test
    void reportsPerDiskCapacitySeparatelyFromTotalInstanceStorage() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            InstanceTypeInfo type = ec2.describeInstanceTypes(r -> r.instanceTypesWithStrings("m5d.4xlarge"))
                    .instanceTypes().getFirst();
            assertEquals(600L, type.instanceStorageInfo().totalSizeInGB());
            List<DiskInfo> disks = type.instanceStorageInfo().disks();
            assertEquals(1, disks.size());
            assertEquals(2, disks.getFirst().count());
            assertEquals(300L, disks.getFirst().sizeInGB());
            assertEquals("ssd", disks.getFirst().typeAsString());
        }
    }
}
