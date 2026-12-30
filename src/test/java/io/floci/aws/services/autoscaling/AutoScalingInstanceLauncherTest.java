package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AsgOptionalFields;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.InstanceLaunchRequest;
import io.floci.aws.services.autoscaling.model.InstanceLaunchResult;
import io.floci.aws.services.autoscaling.model.MixedInstancesPolicy;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.Placement;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.OngoingStubbing;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AutoScalingInstanceLauncherTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final AwsException NO_CAPACITY =
            new AwsException("InsufficientInstanceCapacity", "There is no capacity.", 500);

    private final ManualClock clock = new ManualClock(Instant.parse("2026-12-30T00:00:00Z"));
    private AutoScalingGroup group;
    private AutoScalingService service;
    private Ec2Service ec2;
    private AutoScalingInstanceLauncher launcher;

    @BeforeEach
    void createGroup() {
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
        ec2 = mock(Ec2Service.class);
        service = new AutoScalingService();
        service.regionResolver = regions;
        service.storageFactory = storage;
        service.initializeStorage();
        service.createAutoScalingGroup(REGION, "launch-group", null, "lt-1", null, "1", null, 0, 5, 0, 300,
                List.of("us-east-1a"), List.of(), List.of(), List.of(), "EC2", 0, List.of("Default"), Map.of(),
                Map.of(), AsgOptionalFields.none());
        service.ec2Service = ec2;
        group = service.describeAutoScalingGroups(REGION, List.of("launch-group")).getFirst();
        LaunchTemplate template = new LaunchTemplate();
        template.setLaunchTemplateId("lt-1");
        template.setLatestVersionNumber("1");
        template.getData().setImageId("ami-1");
        template.getData().setInstanceType("t3.micro");
        when(ec2.describeLaunchTemplates(eq(REGION), anyList(), anyList(), anyMap())).thenReturn(List.of(template));
        when(ec2.describeLaunchTemplateVersions(eq(REGION), eq("lt-1"), isNull(), anyList()))
                .thenReturn(List.of(template));
        launcher = new AutoScalingInstanceLauncher(service,
                AutoScalingReconcilers.create(service, ec2, mock(ElbV2Service.class)), regions, storage, clock);
    }

    @Test
    void aFailedLaunchKeepsWhatWasLaunchedBeforeIt() {
        whenLaunching().thenReturn(reservation("i-1")).thenThrow(NO_CAPACITY);

        InstanceLaunchResult result = launcher.launch(REGION, "token", request(3, null));

        assertEquals(List.of("i-1"), result.instances().getFirst().instanceIds());
        assertEquals(List.of(new InstanceLaunchResult.Failed(new InstanceLaunchResult.Placed("t3.micro", "on-demand",
                null, "us-east-1a", "use1-az1"), "InsufficientInstanceCapacity", "There is no capacity.")),
                result.errors());
        assertEquals(1, group.getDesiredCapacity());
        assertEquals(List.of("i-1"), group.getInstances().stream().map(AsgInstance::getInstanceId).toList());
    }

    @Test
    void aCapacityFailureIsRetriedThroughTheDesiredCapacityWhenAskedFor() {
        whenLaunching().thenThrow(NO_CAPACITY);

        InstanceLaunchResult result = launcher.launch(REGION, "token", request(2, "retry-with-group-configuration"));

        assertEquals(List.of(), result.instances());
        assertEquals("InsufficientInstanceCapacity", result.errors().getFirst().errorCode());
        assertEquals(2, group.getDesiredCapacity());
    }

    @Test
    void anotherFailureIsNotRetried() {
        whenLaunching().thenThrow(new AwsException("InvalidAMIID.NotFound", "No such image.", 400));

        InstanceLaunchResult result = launcher.launch(REGION, "token", request(2, "retry-with-group-configuration"));

        assertEquals("InvalidAMIID.NotFound", result.errors().getFirst().errorCode());
        assertEquals(0, group.getDesiredCapacity());
    }

    @Test
    void aSuspendedLaunchProcessLaunchesNothing() {
        service.suspendProcesses(REGION, "launch-group", List.of("Launch"));

        InstanceLaunchResult result = launcher.launch(REGION, "token", request(1, null));

        assertEquals(List.of(), result.instances());
        assertEquals("ValidationError", result.errors().getFirst().errorCode());
        assertEquals(0, group.getDesiredCapacity());
    }

    @Test
    void aTokenIsForgottenAfterEightHours() {
        whenLaunching().thenReturn(reservation("i-1")).thenReturn(reservation("i-2"));
        launcher.launch(REGION, "token", request(1, null));

        clock.advance(Duration.ofHours(8).minusSeconds(1));
        assertEquals(List.of("i-1"),
                launcher.launch(REGION, "token", request(1, null)).instances().getFirst().instanceIds());
        clock.advance(Duration.ofSeconds(1));
        assertEquals(List.of("i-2"),
                launcher.launch(REGION, "token", request(1, null)).instances().getFirst().instanceIds());
        assertEquals(2, group.getDesiredCapacity());
    }

    @Test
    void aRepeatAfterAnInterruptedLaunchTakesOverWhatWasLaunched() {
        ArgumentCaptor<String> tokens = ArgumentCaptor.forClass(String.class);
        IllegalStateException crash = new IllegalStateException("Docker went away");
        whenLaunching(tokens, false).thenReturn(reservation("i-1")).thenThrow(crash).thenReturn(reservation("i-2"));

        assertSame(crash, assertThrows(IllegalStateException.class,
                () -> launcher.launch(REGION, "token", request(2, null))));
        assertEquals(1, group.getDesiredCapacity());
        assertEquals(List.of("i-1"), memberIds());

        Reservation accepted = reservation("i-1");
        accepted.getInstances().getFirst().setClientToken(tokens.getAllValues().getFirst());
        when(ec2.describeInstances(REGION, List.of(), null)).thenReturn(List.of(accepted));
        assertEquals("IdempotentParameterMismatch", assertThrows(AwsException.class,
                () -> launcher.launch(REGION, "token", request(1, null))).getErrorCode());
        InstanceLaunchResult result = launcher.launch(REGION, "token", request(2, null));

        assertEquals(List.of("i-1", "i-2"), result.instances().getFirst().instanceIds());
        assertEquals(2, group.getDesiredCapacity());
        assertEquals(List.of("i-1", "i-2"), memberIds());
        assertEquals(tokens.getAllValues().get(1), tokens.getAllValues().get(2), "the token of the second instance");
    }

    @Test
    void aRepeatGetsTheFirstAnswerAfterTheGroupIsGone() {
        whenLaunching().thenReturn(reservation("i-1"));
        InstanceLaunchResult first = launcher.launch(REGION, "token", request(1, null));
        group.getInstances().clear();
        service.deleteAutoScalingGroup(REGION, "launch-group", true);

        assertEquals(first, launcher.launch(REGION, "token", request(1, null)));
        assertEquals("ValidationError", assertThrows(AwsException.class,
                () -> launcher.launch(REGION, "another", request(1, null))).getErrorCode());
    }

    @Test
    void aGroupBuyingOnlySpotGetsSpotInstances() {
        buyOnDemand(0);
        Reservation spot = reservation("i-1");
        spot.getInstances().getFirst().setSpot(true);
        whenLaunching(ArgumentCaptor.forClass(String.class), true).thenReturn(spot);

        assertEquals("spot", launcher.launch(REGION, "token", request(1, null)).instances().getFirst().placed()
                .marketType());
    }

    @Test
    void eachLaunchCountsTheAddressesTheOnesBeforeItTook() {
        group.setSubnetIds(List.of("subnet-1", "subnet-2"));
        when(ec2.describeSubnets(REGION, group.getSubnetIds(), Map.of()))
                .thenReturn(List.of(subnet("subnet-1", 2), subnet("subnet-2", 1)));
        ArgumentCaptor<String> subnets = ArgumentCaptor.forClass(String.class);
        when(ec2.runInstances(eq(REGION), any(), any(), anyInt(), anyInt(), any(), anyList(), subnets.capture(),
                any(), anyList(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any(), anyBoolean(),
                any(), any(), any(), eq(false), isNull(), isNull()))
                .thenReturn(reservation("i-1")).thenReturn(reservation("i-2")).thenReturn(reservation("i-3"));

        launcher.launch(REGION, "token", request(3, null));

        assertEquals(List.of("subnet-1", "subnet-1", "subnet-2"), subnets.getAllValues());
    }

    @Test
    void aGroupBuyingOnBothMarketsIsRefused() {
        buyOnDemand(50);

        assertEquals("Your MixedInstancesPolicy must use a single market option in order to use this API 0 your "
                + "OnDemandPercentageAboveBaseCapacity must be either 0 or 100", assertThrows(AwsException.class,
                () -> launcher.launch(REGION, "token", request(1, null))).getMessage());
    }

    @Test
    void aGroupWithALaunchConfigurationIsRefused() {
        group.setLaunchConfigurationName("configuration");

        assertEquals("ValidationError", assertThrows(AwsException.class,
                () -> launcher.launch(REGION, "token", request(1, null))).getErrorCode());
    }

    private void buyOnDemand(int percentage) {
        MixedInstancesPolicy policy = new MixedInstancesPolicy();
        MixedInstancesPolicy.InstancesDistribution distribution = new MixedInstancesPolicy.InstancesDistribution();
        distribution.setOnDemandPercentageAboveBaseCapacity(percentage);
        policy.setInstancesDistribution(distribution);
        group.setMixedInstancesPolicy(policy);
    }

    private List<String> memberIds() {
        return group.getInstances().stream().map(AsgInstance::getInstanceId).toList();
    }

    private OngoingStubbing<Reservation> whenLaunching() {
        return whenLaunching(ArgumentCaptor.forClass(String.class), false);
    }

    private OngoingStubbing<Reservation> whenLaunching(ArgumentCaptor<String> tokens, boolean spot) {
        return when(ec2.runInstances(eq(REGION), any(), any(), anyInt(), anyInt(), any(), anyList(), any(),
                tokens.capture(), anyList(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any(), eq(spot), isNull(), isNull()));
    }

    private static Subnet subnet(String id, int availableIpAddresses) {
        Subnet subnet = new Subnet();
        subnet.setSubnetId(id);
        subnet.setAvailabilityZone("us-east-1a");
        subnet.setCidrBlock("10.0.0.0/28");
        subnet.setAvailableIpAddressCount(availableIpAddresses);
        return subnet;
    }

    private static InstanceLaunchRequest request(int capacity, String retryStrategy) {
        return new InstanceLaunchRequest("launch-group", capacity, List.of(), List.of(), List.of(), retryStrategy);
    }

    private static Reservation reservation(String id) {
        Instance instance = new Instance();
        instance.setInstanceId(id);
        instance.setInstanceType("t3.micro");
        instance.setRegion(REGION);
        instance.setPlacement(new Placement("us-east-1a"));
        instance.setState(InstanceState.running());
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(instance));
        return reservation;
    }
}
