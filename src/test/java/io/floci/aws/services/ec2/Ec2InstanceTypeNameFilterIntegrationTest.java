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
import static org.hamcrest.Matchers.hasItems;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class Ec2InstanceTypeNameFilterIntegrationTest {

    @Test
    void matchesExactAndWildcardValuesWithinTheRequestedTypes() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<String> names = ec2.describeInstanceTypes(r -> r
                            .instanceTypesWithStrings("r6gd.large", "t3.small", "r6g.large")
                            .filters(f -> f.name("instance-type").values("r6gd.large", "t3.*")))
                    .instanceTypes().stream().map(InstanceTypeInfo::instanceTypeAsString).toList();
            assertThat(names, containsInAnyOrder("r6gd.large", "t3.small"));
        }
    }

    @Test
    void intersectsRepeatedNameFiltersAcrossTheCatalog() {
        Filter family = Filter.builder().name("instance-type").values("r6g*").build();
        Filter size = Filter.builder().name("instance-type").values("*.large").build();
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            List<String> names = ec2.describeInstanceTypes(r -> r.filters(family, size))
                    .instanceTypes().stream().map(InstanceTypeInfo::instanceTypeAsString).toList();
            assertThat(names, hasItems("r6g.large", "r6gd.large"));
            for (String name : names) {
                assertTrue(name.startsWith("r6g") && name.endsWith(".large"), name);
            }
        }
    }

    @Test
    void aCaseMismatchReturnsNoTypes() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1)) {
            assertTrue(ec2.describeInstanceTypes(r -> r.filters(f -> f.name("instance-type").values("R6GD.*")))
                    .instanceTypes().isEmpty());
        }
    }
}
