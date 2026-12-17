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
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class Ec2InstanceTypeCapabilityFilterIntegrationTest {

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
}
