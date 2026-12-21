package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.InstanceTypeInfo;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class Ec2InstanceTypeUsageClassFilterIntegrationTest {

    private static final String USAGE_CLASS = "supported-usage-class";

    @Test
    void acceptsAnyRequestedClassReportedByTheInstanceType() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            List<InstanceTypeInfo> types = ec2.describeInstanceTypes(r -> r.instanceTypesWithStrings("t3.small")
                    .filters(f -> f.name(USAGE_CLASS).values("capacity-block", "spot"))).instanceTypes();

            assertEquals(List.of("t3.small"), types.stream().map(InstanceTypeInfo::instanceTypeAsString).toList());
            assertTrue(types.getFirst().supportedUsageClassesAsStrings().contains("spot"));
        }
    }

    @Test
    void rejectsAnExplicitTypeThatDoesNotSupportTheRequestedClass() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            assertTrue(ec2.describeInstanceTypes(r -> r.instanceTypesWithStrings("t3.small")
                    .filters(f -> f.name(USAGE_CLASS).values("capacity-block"))).instanceTypes().isEmpty());
        }
    }

    @Test
    void eachUsageClassFilterMustMatch() {
        Filter spot = Filter.builder().name(USAGE_CLASS).values("spot").build();
        Filter onDemand = Filter.builder().name(USAGE_CLASS).values("on-demand").build();
        Filter wrongCase = Filter.builder().name(USAGE_CLASS).values("SPOT").build();
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            assertEquals(1, ec2.describeInstanceTypes(r -> r.instanceTypesWithStrings("t3.small")
                    .filters(spot, onDemand)).instanceTypes().size());
            assertTrue(ec2.describeInstanceTypes(r -> r.instanceTypesWithStrings("t3.small")
                    .filters(spot, wrongCase)).instanceTypes().isEmpty());
        }
    }
}
