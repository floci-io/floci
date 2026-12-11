package io.floci.aws.services.ec2;

import io.floci.aws.core.common.XmlParser;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static io.floci.aws.testing.Ec2QueryHandlerFixtures.ok;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.queryHandler;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.send;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * RunInstances' ClientToken, as the AWS SDKs fill it in and send it again when they retry a call whose answer
 * was lost. A retry with the token and the first call's parameters returns the first call's reservation and
 * launches nothing; the token with another image or instance type fails with IdempotentParameterMismatch;
 * a dry run does not use the token up; without a token every call launches.
 */
class Ec2RunInstancesClientTokenTest {

    private static final String TOKEN = "9d1c7f0e-3b2a-4c5d-8e6f-7a8b9c0d1e2f";
    private static final String AMI = "ami-0abcdef1234567890";
    private static final String OTHER_AMI = "ami-0fedcba9876543210";

    private final Ec2QueryHandler handler = queryHandler(mockModeService());

    @Test
    void aRetryWithTheSameTokenReturnsTheFirstReservation() {
        String first = ok(handler, "RunInstances", launch(TOKEN, AMI, "t3.micro", "2"));
        String retry = ok(handler, "RunInstances", launch(TOKEN, AMI, "t3.micro", "2"));

        assertEquals(reservationId(first), reservationId(retry));
        assertEquals(instanceIds(first), instanceIds(retry));
        assertEquals(2, instanceIds(first).size());
        assertEquals(instanceIds(first), describedInstanceIds());
    }

    @Test
    void theSameTokenWithAnotherImageOrInstanceTypeIsAMismatch() {
        String first = ok(handler, "RunInstances", launch(TOKEN, AMI, "t3.micro", "1"));

        assertMismatch(send(handler, "RunInstances", launch(TOKEN, OTHER_AMI, "t3.micro", "1")));
        assertMismatch(send(handler, "RunInstances", launch(TOKEN, AMI, "t3.small", "1")));
        assertEquals(instanceIds(first), describedInstanceIds());
    }

    /** Every parameter of the request counts, not only the image and the instance type. */
    @Test
    void theSameTokenWithAnotherCountOrUserDataIsAMismatch() {
        String first = ok(handler, "RunInstances", launch(TOKEN, AMI, "t3.micro", "1"));

        assertMismatch(send(handler, "RunInstances", launch(TOKEN, AMI, "t3.micro", "2")));
        assertMismatch(send(handler, "RunInstances", launch(TOKEN, AMI, "t3.micro", "1",
                "UserData", "IyEvYmluL3NoCg==")));
        assertEquals(instanceIds(first), describedInstanceIds());
    }

    /** The retry is matched on the request as sent, so a launch template's new default does not change it. */
    @Test
    void aRetryNamingATemplateWhoseDefaultMovedReturnsTheFirstReservation() {
        ok(handler, "CreateLaunchTemplate", "LaunchTemplateName", "web",
                "LaunchTemplateData.ImageId", AMI, "LaunchTemplateData.InstanceType", "t3.micro");
        String[] request = {"LaunchTemplate.LaunchTemplateName", "web", "LaunchTemplate.Version", "$Default",
                "MinCount", "1", "MaxCount", "1", "ClientToken", TOKEN};
        String first = ok(handler, "RunInstances", request);
        ok(handler, "CreateLaunchTemplateVersion", "LaunchTemplateName", "web",
                "LaunchTemplateData.ImageId", OTHER_AMI, "LaunchTemplateData.InstanceType", "t3.small");
        ok(handler, "ModifyLaunchTemplate", "LaunchTemplateName", "web", "SetDefaultVersion", "2");

        assertEquals(reservationId(first), reservationId(ok(handler, "RunInstances", request)));
        assertEquals(instanceIds(first), describedInstanceIds());
    }

    /** {@code Placement.AvailabilityZone} makes the token zonal as a subnet does. */
    @Test
    void theSameTokenInAnotherPlacementZoneIsAnotherLaunch() {
        String first = ok(handler, "RunInstances", launch(TOKEN, AMI, "t3.micro", "1",
                "Placement.AvailabilityZone", "us-east-1a"));
        String other = ok(handler, "RunInstances", launch(TOKEN, AMI, "t3.micro", "1",
                "Placement.AvailabilityZone", "us-east-1b"));

        assertNotEquals(reservationId(first), reservationId(other));
        assertEquals("us-east-1a", XmlParser.extractFirst(first, "availabilityZone", null));
        assertEquals("us-east-1b", XmlParser.extractFirst(other, "availabilityZone", null));
        assertEquals(reservationId(first), reservationId(ok(handler, "RunInstances", launch(TOKEN, AMI, "t3.micro",
                "1", "Placement.AvailabilityZone", "us-east-1a"))));
    }

    @Test
    void aDryRunDoesNotUseTheTokenUp() {
        List<String> params = new ArrayList<>(List.of(launch(TOKEN, OTHER_AMI, "t3.micro", "1")));
        params.addAll(List.of("DryRun", "true"));
        assertEquals(412, send(handler, "RunInstances", params.toArray(String[]::new)).getStatus());

        String first = ok(handler, "RunInstances", launch(TOKEN, AMI, "t3.micro", "1"));

        assertEquals(instanceIds(first), describedInstanceIds());
    }

    @Test
    void withoutATokenEveryCallLaunches() {
        String first = ok(handler, "RunInstances", launch(null, AMI, "t3.micro", "1"));
        String second = ok(handler, "RunInstances", launch(null, AMI, "t3.micro", "1"));

        assertNotEquals(reservationId(first), reservationId(second));
        assertEquals(2, describedInstanceIds().size());
    }

    /** Launches that race with one token are held apart by the token's lock, so one reservation is made. */
    @Test
    void concurrentLaunchesWithOneTokenLaunchOnce() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            for (int round = 0; round < 30; round++) {
                Ec2QueryHandler racing = queryHandler(mockModeService());
                CountDownLatch go = new CountDownLatch(1);
                List<Future<String>> reservations = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    reservations.add(pool.submit(() -> {
                        go.await();
                        return reservationId(ok(racing, "RunInstances", launch(TOKEN, AMI, "t3.micro", "1")));
                    }));
                }
                go.countDown();
                Set<String> distinct = ConcurrentHashMap.newKeySet();
                for (Future<String> reservation : reservations) {
                    distinct.add(reservation.get());
                }
                assertEquals(1, distinct.size(), "round " + round + ": " + distinct);
                assertEquals(1, instanceIds(ok(racing, "DescribeInstances")).size(), "round " + round);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /** With a subnet the token is zonal: it launches once in each Availability Zone. */
    @Test
    void theSameTokenWithASubnetInAnotherZoneLaunchesThere() {
        List<String> subnets = defaultSubnetsInTwoZones();
        String first = ok(handler, "RunInstances", launch(TOKEN, AMI, "t3.micro", "1", "SubnetId", subnets.get(0)));
        String other = ok(handler, "RunInstances", launch(TOKEN, AMI, "t3.micro", "1", "SubnetId", subnets.get(1)));

        assertNotEquals(reservationId(first), reservationId(other));
        assertEquals(reservationId(other), reservationId(
                ok(handler, "RunInstances", launch(TOKEN, AMI, "t3.micro", "1", "SubnetId", subnets.get(1)))));
        assertEquals(2, describedInstanceIds().size());
    }

    /** CreateFleet passes its token to each launch it makes, and a fleet launch is not a RunInstances call. */
    @Test
    void aFleetWithATokenLaunchesEachInstanceAndRunInstancesDoesNotReplayIt() {
        ok(handler, "CreateLaunchTemplate", "LaunchTemplateName", "fleet",
                "LaunchTemplateData.ImageId", AMI, "LaunchTemplateData.InstanceType", "t3.micro");
        String fleet = ok(handler, "CreateFleet", "Type", "instant", "ClientToken", TOKEN,
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateName", "fleet",
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.Version", "1",
                "TargetCapacitySpecification.TotalTargetCapacity", "2");
        assertEquals(2, describedInstanceIds().size(), fleet);

        String launched = ok(handler, "RunInstances", launch(TOKEN, AMI, "t3.micro", "1"));

        assertEquals(1, instanceIds(launched).size());
        assertEquals(3, describedInstanceIds().size());
    }

    /** A RunInstances request for {@code count} instances; a null token is left out. */
    private static String[] launch(String token, String imageId, String instanceType, String count,
                                   String... extra) {
        List<String> params = new ArrayList<>(List.of("ImageId", imageId, "InstanceType", instanceType,
                "MinCount", count, "MaxCount", count));
        params.addAll(List.of(extra));
        if (token != null) {
            params.addAll(List.of("ClientToken", token));
        }
        return params.toArray(String[]::new);
    }

    /** A default subnet in each of two Availability Zones. */
    private List<String> defaultSubnetsInTwoZones() {
        String body = ok(handler, "DescribeSubnets");
        List<String> ids = XmlParser.extractAll(body, "subnetId");
        List<String> zones = XmlParser.extractAll(body, "availabilityZone");
        int other = zones.indexOf(zones.stream().filter(zone -> !zone.equals(zones.getFirst())).findFirst()
                .orElseThrow());
        return List.of(ids.getFirst(), ids.get(other));
    }

    private List<String> describedInstanceIds() {
        return instanceIds(ok(handler, "DescribeInstances"));
    }

    private static List<String> instanceIds(String body) {
        return XmlParser.extractAll(body, "instanceId").stream().distinct().sorted().toList();
    }

    private static String reservationId(String body) {
        return XmlParser.extractFirst(body, "reservationId", null);
    }

    private static void assertMismatch(Response response) {
        String body = String.valueOf(response.getEntity());
        assertEquals(400, response.getStatus(), body);
        assertEquals("IdempotentParameterMismatch", XmlParser.extractFirst(body, "Code", null), body);
    }
}
