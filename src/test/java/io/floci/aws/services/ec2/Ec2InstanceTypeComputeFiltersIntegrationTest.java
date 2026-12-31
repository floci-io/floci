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
class Ec2InstanceTypeComputeFiltersIntegrationTest {

    private static final String VCPUS = "vcpu-info.default-vcpus";
    private static final String MEMORY = "memory-info.size-in-mib";
    private static final List<String> TYPES = List.of("t2.small", "t3.small", "r6gd.xlarge");

    @ParameterizedTest
    @CsvSource({
            "vcpu-info.default-vcpus, 1, t2.small",
            "memory-info.size-in-mib, 32768, r6gd.xlarge"
    })
    void filtersNamedTypesByComputeCapacity(String name, String value, String expected) {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<String> types = ec2.describeInstanceTypes(r -> r.instanceTypesWithStrings(TYPES)
                            .filters(f -> f.name(name).values(value)))
                    .instanceTypes().stream().map(InstanceTypeInfo::instanceTypeAsString).toList();
            assertEquals(List.of(expected), types);
        }
    }

    @Test
    void intersectsRepeatedCpuFiltersWithMemoryAndStorageAcrossTheCatalog() {
        Filter smallOrLarge = Filter.builder().name(VCPUS).values("1", "4").build();
        Filter mediumOrLarge = Filter.builder().name(VCPUS).values("2", "4").build();
        Filter memory = Filter.builder().name(MEMORY).values("32768").build();
        Filter localDisks = Filter.builder().name("instance-storage-supported").values("true").build();
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<InstanceTypeInfo> types = ec2.describeInstanceTypes(r -> r
                    .filters(smallOrLarge, mediumOrLarge, memory, localDisks)).instanceTypes();
            assertTrue(types.stream().anyMatch(type -> type.instanceTypeAsString().equals("r6gd.xlarge")));
            for (InstanceTypeInfo type : types) {
                assertEquals(4, type.vCpuInfo().defaultVCpus(), type.instanceTypeAsString());
                assertEquals(32768L, type.memoryInfo().sizeInMiB(), type.instanceTypeAsString());
                assertTrue(type.instanceStorageSupported(), type.instanceTypeAsString());
            }
        }
    }
}
