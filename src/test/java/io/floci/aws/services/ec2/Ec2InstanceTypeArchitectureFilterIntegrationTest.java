package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.InstanceTypeInfo;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class Ec2InstanceTypeArchitectureFilterIntegrationTest {

    private static final String ARCHITECTURE = "processor-info.supported-architecture";

    @Test
    void matchesAnyRequestedArchitectureIncludingASecondaryArchitecture() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<String> names = ec2.describeInstanceTypes(r -> r
                            .instanceTypesWithStrings("t2.small", "t3.small", "r6gd.large")
                            .filters(f -> f.name(ARCHITECTURE).values("i386", "arm64")))
                    .instanceTypes().stream().map(InstanceTypeInfo::instanceTypeAsString).toList();
            assertThat(names, containsInAnyOrder("t2.small", "r6gd.large"));
        }
    }

    @Test
    void intersectsArchitectureFiltersWithEachOtherAndWithCpuCount() {
        Filter x86 = Filter.builder().name(ARCHITECTURE).values("x86_64").build();
        Filter i386 = Filter.builder().name(ARCHITECTURE).values("i386").build();
        Filter oneCpu = Filter.builder().name("vcpu-info.default-vcpus").values("1").build();
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<InstanceTypeInfo> types = ec2.describeInstanceTypes(r -> r.filters(x86, i386, oneCpu)).instanceTypes();
            assertTrue(types.stream().anyMatch(type -> type.instanceTypeAsString().equals("t2.small")));
            for (InstanceTypeInfo type : types) {
                assertTrue(type.processorInfo().supportedArchitecturesAsStrings().containsAll(List.of("x86_64", "i386")),
                        type.instanceTypeAsString());
                assertEquals(1, type.vCpuInfo().defaultVCpus(), type.instanceTypeAsString());
            }
        }
    }

    @Test
    void architectureValuesAreCaseSensitive() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            assertTrue(ec2.describeInstanceTypes(r -> r.instanceTypesWithStrings("r6gd.large")
                    .filters(f -> f.name(ARCHITECTURE).values("ARM64"))).instanceTypes().isEmpty());
        }
    }
}
