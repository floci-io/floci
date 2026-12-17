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
}
