package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DescribeInstancesResponse;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.Reservation;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.RunInstancesResponse;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * DescribeInstances pages by instance with MaxResults and NextToken, and refuses a filter name its API reference
 * does not list before it looks at the page size.
 */
@QuarkusTest
class Ec2DescribeInstancesPaginationIntegrationTest {

    @Test
    void maxResultsPagesInstancesAndKeepsTheReservationOnEachPage() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            RunInstancesResponse run = client.runInstances(request -> request.imageId("ami-0abcdef1234567890")
                    .instanceType("t3.micro").minCount(6).maxCount(6));
            List<String> ids = run.instances().stream().map(Instance::instanceId).toList();
            try {
                Filter launched = Filter.builder().name("instance-id").values(ids).build();

                DescribeInstancesResponse first = client.describeInstances(
                        request -> request.filters(launched).maxResults(5));
                assertEquals(5, instanceIds(first).size());
                assertNotNull(first.nextToken());
                assertEquals(run.reservationId(), first.reservations().getFirst().reservationId());
                assertEquals(run.ownerId(), first.reservations().getFirst().ownerId());

                DescribeInstancesResponse second = client.describeInstances(
                        request -> request.filters(launched).maxResults(5).nextToken(first.nextToken()));
                assertEquals(1, instanceIds(second).size());
                assertNull(second.nextToken());
                assertEquals(run.reservationId(), second.reservations().getFirst().reservationId());

                DescribeInstancesResponse rest = client.describeInstances(
                        request -> request.filters(launched).nextToken(first.nextToken()));
                assertEquals(instanceIds(second), instanceIds(rest));
                assertNull(rest.nextToken());

                List<String> seen = new ArrayList<>(instanceIds(first));
                seen.addAll(instanceIds(second));
                assertEquals(ids.stream().sorted().toList(), seen.stream().sorted().toList());
            } finally {
                client.terminateInstances(request -> request.instanceIds(ids));
            }
        }
    }

    @Test
    void maxResultsWithInstanceIdsIsRejected() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            RunInstancesResponse run = client.runInstances(request -> request.imageId("ami-0abcdef1234567890")
                    .instanceType("t3.micro").minCount(1).maxCount(1));
            String id = run.instances().getFirst().instanceId();
            try {
                Ec2Exception error = assertThrows(Ec2Exception.class,
                        () -> client.describeInstances(request -> request.instanceIds(id).maxResults(5)));
                assertEquals("InvalidParameterCombination", error.awsErrorDetails().errorCode());
            } finally {
                client.terminateInstances(request -> request.instanceIds(id));
            }
        }
    }

    @Test
    void maxResultsBelowFiveIsRejected() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Ec2Exception error = assertThrows(Ec2Exception.class,
                    () -> client.describeInstances(request -> request.maxResults(1)));
            assertEquals("InvalidParameterValue", error.awsErrorDetails().errorCode());
            assertEquals("Value ( 1 ) for parameter maxResults is invalid. Expecting a value greater than 5.",
                    error.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void instanceIdsWithMaxResultsBelowFiveReportsTheCombination() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Ec2Exception error = assertThrows(Ec2Exception.class, () -> client.describeInstances(
                    request -> request.instanceIds("i-0123456789abcdef0").maxResults(4)));
            assertEquals("InvalidParameterCombination", error.awsErrorDetails().errorCode());
        }
    }

    @Test
    void aFilterNameTheReferenceDoesNotListIsRefused() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            for (String name : List.of("instance-state", "subnetId", "subnet_id", "availabilityZone")) {
                Filter unknown = Filter.builder().name(name).values("x").build();
                Ec2Exception error = assertThrows(Ec2Exception.class,
                        () -> client.describeInstances(request -> request.filters(unknown)));
                assertEquals("InvalidParameterValue", error.awsErrorDetails().errorCode());
                assertEquals("The filter '" + name + "' is invalid", error.awsErrorDetails().errorMessage());
            }
        }
    }

    @Test
    void anUnknownFilterNameIsReportedBeforeMaxResultsBelowFive() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Filter unknown = Filter.builder().name("bogus-filter-name").values("x").build();
            Ec2Exception error = assertThrows(Ec2Exception.class,
                    () -> client.describeInstances(request -> request.filters(unknown).maxResults(1)));
            assertEquals("InvalidParameterValue", error.awsErrorDetails().errorCode());
            assertEquals("The filter 'bogus-filter-name' is invalid", error.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void instanceIdsWithMaxResultsReportTheCombinationBeforeAnUnknownFilterName() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Filter unknown = Filter.builder().name("bogus-filter-name").values("x").build();
            Ec2Exception error = assertThrows(Ec2Exception.class, () -> client.describeInstances(
                    request -> request.instanceIds("i-0123456789abcdef0").filters(unknown).maxResults(5)));
            assertEquals("InvalidParameterCombination", error.awsErrorDetails().errorCode());
        }
    }

    @Test
    void documentedFilterNamesAndTagFiltersAreAccepted() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            RunInstancesResponse run = client.runInstances(request -> request.imageId("ami-0abcdef1234567890")
                    .instanceType("t3.micro").minCount(1).maxCount(1)
                    .tagSpecifications(spec -> spec.resourceType(ResourceType.INSTANCE)
                            .tags(tag -> tag.key("filter-names").value("documented"))));
            String id = run.instances().getFirst().instanceId();
            try {
                List<Filter> filters = List.of(
                        Filter.builder().name("tag:filter-names").values("documented").build(),
                        Filter.builder().name("tag-key").values("filter-names").build(),
                        Filter.builder().name("tag-value").values("documented").build(),
                        Filter.builder().name("instance-id").values(id).build(),
                        Filter.builder().name("network-interface.addresses.private-ip-address").values("*").build(),
                        Filter.builder().name("capacity-reservation-specification.capacity-reservation-target"
                                + ".capacity-reservation-resource-group-arn").values("*").build());
                assertEquals(List.of(id),
                        instanceIds(client.describeInstances(request -> request.filters(filters))));
                assertEquals(List.of(id),
                        instanceIds(client.describeInstances(request -> request.filters(filters).maxResults(5))));
            } finally {
                client.terminateInstances(request -> request.instanceIds(id));
            }
        }
    }

    @Test
    void invalidNextTokenIsRejected() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Ec2Exception error = assertThrows(Ec2Exception.class,
                    () -> client.describeInstances(request -> request.maxResults(5).nextToken("not-a-token")));
            assertEquals("InvalidParameterValue", error.awsErrorDetails().errorCode());
        }
    }

    private static List<String> instanceIds(DescribeInstancesResponse response) {
        return response.reservations().stream().map(Reservation::instances)
                .flatMap(List::stream).map(Instance::instanceId).toList();
    }
}
