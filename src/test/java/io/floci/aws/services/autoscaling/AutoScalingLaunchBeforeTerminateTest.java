package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.InstanceMaintenancePolicy;
import io.floci.aws.services.autoscaling.model.InstanceRefresh;
import io.floci.aws.services.autoscaling.model.InstanceRefreshReplacement;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.services.elb.ElbClassicService;
import io.floci.aws.services.elbv2.ElbV2Service;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.GROUP;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.REGION;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.member;
import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** Groups that launch a replacement before they terminate what it replaces, by the account setting or their policy. */
class AutoScalingLaunchBeforeTerminateTest {

    private static final String SETTING = "launchBeforeTerminate";
    private static final int CLIENT_TOKEN = 8;

    private final Map<String, Instance> instances = new LinkedHashMap<>();
    private final Set<String> stopped = new HashSet<>();
    private boolean refuseTerminations;
    private final Ec2Service ec2 = mock(Ec2Service.class, this::answer);
    private final AutoScalingService service =
            AutoScalingGroupFixtures.service(mock(ElbV2Service.class), mock(ElbClassicService.class));
    private final AutoScalingReconciler reconciler =
            AutoScalingReconcilers.create(service, ec2, mock(ElbV2Service.class));
    private final AutoScalingGroup group = new AutoScalingGroup();

    @BeforeEach
    void createGroup() {
        service.ec2Service = ec2;
        group.setAutoScalingGroupName(GROUP);
        group.setRegion(REGION);
        group.setMinSize(0);
        group.setMaxSize(2);
        group.setDesiredCapacity(2);
        group.setLaunchTemplateId("lt-web");
        group.setLaunchTemplateVersion("1");
        group.setAvailabilityZones(new ArrayList<>(List.of("us-east-1a")));
        for (String id : List.of("i-a", "i-b")) {
            instances.put(id, instance(id, InstanceState.running(), null));
            AsgInstance member = member(id, "InService");
            member.setHealthStatus("Healthy");
            group.getInstances().add(member);
        }
        service.groups.put(REGION + "::" + GROUP, group);
    }

    @Test
    void anUnhealthyMemberStaysUntilItsReplacementIsInService() {
        service.putAccountSetting(REGION, SETTING, "enabled");
        service.setInstanceHealth(REGION, "i-a", "Unhealthy", true);

        reconciler.reconcile(group);
        reconciler.reconcile(group);
        assertEquals(List.of("i-a", "i-b", "i-1"), memberIds());

        finishLaunches();
        reconcileTwice();
        assertEquals(List.of("i-b", "i-1"), memberIds());
        assertEquals("terminated", instances.get("i-a").getState().getName());
    }

    @Test
    void unhealthyMembersAreReplacedWithinTheSurplus() {
        service.putAccountSetting(REGION, SETTING, "enabled");
        service.setInstanceHealth(REGION, "i-a", "Unhealthy", true);
        service.setInstanceHealth(REGION, "i-b", "Unhealthy", true);

        reconcileTwice();
        assertEquals(List.of("i-a", "i-b", "i-1"), memberIds());
        for (int pass = 0; pass < 6; pass++) {
            finishLaunches();
            reconciler.reconcile(group);
            assertTrue(inService() >= 2 && group.getInstances().size() <= 3, memberIds().toString());
        }
        assertEquals(List.of("i-1", "i-2"), memberIds());
    }

    @ParameterizedTest
    @CsvSource({"enabled, 90, 110, false", "disabled, 100, 150, true", "disabled, 90, 120, false",
            "enabled, 100, 100, false", "disabled, , , false"})
    void thePolicyOfTheGroupComesBeforeTheSetting(String setting, Integer min, Integer max, boolean launchesFirst) {
        service.putAccountSetting(REGION, SETTING, setting);
        if (min != null) {
            group.setInstanceMaintenancePolicy(new InstanceMaintenancePolicy(min, max));
        }
        service.setInstanceHealth(REGION, "i-a", "Unhealthy", true);

        reconciler.reconcile(group);

        assertEquals(launchesFirst ? List.of("i-a", "i-b", "i-1") : List.of("i-b", "i-1"), memberIds());
    }

    @Test
    void aRefreshReplacesTheMembersOneByOneWithoutLosingCapacity() {
        service.putAccountSetting(REGION, SETTING, "enabled");
        InstanceRefresh refresh = service.startInstanceRefresh(REGION, GROUP, new InstanceRefresh());

        reconcileTwice();
        assertEquals(List.of("i-a", "i-b", "i-1"), memberIds());
        assertEquals(0, refresh.getPercentageComplete());

        finishLaunches();
        reconciler.reconcile(group);
        assertEquals(List.of("i-b", "i-1", "i-2"), memberIds());
        assertEquals(50, refresh.getPercentageComplete());

        finishLaunches();
        reconciler.reconcile(group);
        assertEquals(List.of("i-1", "i-2"), memberIds());
        assertEquals("Successful", refresh.getStatus());
    }

    @ParameterizedTest
    @CsvSource({"enabled, 50, , false", "enabled, 100, , false", "disabled, 100, 100, true",
            "disabled, 100, 150, true"})
    void thePreferencesOfARefreshComeFirst(String setting, Integer min, Integer max, boolean launchesFirst) {
        service.putAccountSetting(REGION, SETTING, setting);
        InstanceRefresh requested = new InstanceRefresh();
        requested.setMinHealthyPercentage(min);
        requested.setMaxHealthyPercentage(max);
        service.startInstanceRefresh(REGION, GROUP, requested);

        reconciler.reconcile(group);

        assertEquals(launchesFirst ? List.of("i-a", "i-b", "i-1") : List.of("i-1", "i-2"), memberIds());
    }

    @Test
    void aRefreshGoesOnWhenTheSettingIsTurnedOff() {
        service.putAccountSetting(REGION, SETTING, "enabled");
        InstanceRefresh refresh = service.startInstanceRefresh(REGION, GROUP, new InstanceRefresh());
        service.putAccountSetting(REGION, SETTING, "disabled");

        for (int pass = 0; pass < 3; pass++) {
            reconciler.reconcile(group);
            finishLaunches();
        }

        assertEquals(List.of("i-1", "i-2"), memberIds());
        assertEquals("Successful", refresh.getStatus());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancellingLetsTheReplacementInFlightTakeOver(boolean wait) {
        service.putAccountSetting(REGION, SETTING, "enabled");
        InstanceRefresh refresh = service.startInstanceRefresh(REGION, GROUP, new InstanceRefresh());
        reconciler.reconcile(group);

        service.cancelInstanceRefresh(REGION, GROUP, wait);
        assertEquals(wait ? "Cancelling" : "Cancelled", refresh.getStatus());
        finishLaunches();
        reconcileTwice();

        assertEquals(List.of("i-b", "i-1"), memberIds());
        assertEquals("Cancelled", refresh.getStatus());
    }

    @Test
    void aCancellationEndsWhenTheReplacementInFlightFailsToLaunch() {
        InstanceRefresh refresh = startRefresh();
        reconciler.reconcile(group);
        service.cancelInstanceRefresh(REGION, GROUP, true);
        assertEquals("Cancelling", refresh.getStatus());

        instances.get("i-1").setState(InstanceState.terminated());
        reconciler.reconcile(group);

        assertEquals(List.of("i-a", "i-b"), memberIds());
        assertEquals("Cancelled", refresh.getStatus());
        assertEquals(2, service.startInstanceRefresh(REGION, GROUP, new InstanceRefresh()).getReplacements().size());
    }

    @Test
    void aCancellationWaitsForTheTerminationInFlightOnceTheReplacementHasGone() {
        group.getInstances().removeLast();
        group.setDesiredCapacity(1);
        InstanceRefresh refresh = startRefresh();
        reconciler.reconcile(group);
        finishLaunches();
        refuseTerminations = true;
        reconciler.reconcile(group);
        service.cancelInstanceRefresh(REGION, GROUP, true);
        stopped.add("i-1");
        reconciler.reconcile(group);
        assertEquals(List.of("i-a"), memberIds());
        assertEquals("Cancelling", refresh.getStatus());

        refuseTerminations = false;
        reconciler.reconcile(group);
        assertEquals("terminated", instances.get("i-a").getState().getName());
        assertEquals("Cancelled", refresh.getStatus());
    }

    @Test
    void aRefreshStartedAfterACancellationLeavesTheInstanceBeingReplacedAlone() {
        startRefresh();
        reconciler.reconcile(group);
        service.cancelInstanceRefresh(REGION, GROUP, false);

        InstanceRefresh next = service.startInstanceRefresh(REGION, GROUP, new InstanceRefresh());

        assertEquals(List.of("i-b", "i-1"),
                next.getReplacements().stream().map(InstanceRefreshReplacement::getOriginalInstanceId).toList());
    }

    @Test
    void aCancelledRefreshTerminatesNothingWhileTerminateIsSuspended() {
        InstanceRefresh refresh = startRefresh();
        reconciler.reconcile(group);
        service.suspendProcesses(REGION, GROUP, List.of("Terminate"));
        service.cancelInstanceRefresh(REGION, GROUP, true);
        finishLaunches();
        reconcileTwice();
        assertEquals(List.of("i-a", "i-b", "i-1"), memberIds());
        assertEquals("Cancelling", refresh.getStatus());

        service.resumeProcesses(REGION, GROUP, List.of("Terminate"));
        reconciler.reconcile(group);
        assertEquals(List.of("i-b", "i-1"), memberIds());
        assertEquals("Cancelled", refresh.getStatus());
    }

    @Test
    void aReplacementIsNotCompleteUntilItsOriginalIsTerminated() {
        InstanceRefresh refresh = startRefresh();
        reconciler.reconcile(group);
        finishLaunches();
        refuseTerminations = true;
        reconcileTwice();
        assertEquals("Terminating", group.getInstances().getFirst().getLifecycleState());
        assertEquals(0, refresh.getPercentageComplete());

        refuseTerminations = false;
        reconciler.reconcile(group);
        assertEquals("terminated", instances.get("i-a").getState().getName());
        assertEquals(50, refresh.getPercentageComplete());
    }

    @Test
    void anInstanceMovedToStandbyIsLeftOutOfTheRefresh() {
        InstanceRefresh refresh = startRefresh();
        service.enterStandby(REGION, GROUP, List.of("i-a"), true);

        for (int pass = 0; pass < 4; pass++) {
            reconciler.reconcile(group);
            finishLaunches();
        }

        assertEquals(List.of("i-a", "i-1"), memberIds());
        assertEquals("Successful", refresh.getStatus());
    }

    @Test
    void aReplacementThatStoppedRunningIsLaunchedAgainBeforeTheOriginalGoes() {
        startRefresh();
        reconciler.reconcile(group);
        finishLaunches();
        service.suspendProcesses(REGION, GROUP, List.of("InstanceRefresh"));
        reconciler.reconcile(group);
        stopped.add("i-1");
        reconciler.reconcile(group);
        assertEquals(List.of("i-a", "i-b"), memberIds());

        service.resumeProcesses(REGION, GROUP, List.of("InstanceRefresh"));
        reconcileTwice();
        assertEquals(List.of("i-a", "i-b", "i-2"), memberIds());
    }

    @Test
    void aMinimumAloneTakesTheMaximumOfThePolicy() {
        group.setInstanceMaintenancePolicy(new InstanceMaintenancePolicy(90, 110));
        InstanceRefresh requested = new InstanceRefresh();
        requested.setMinHealthyPercentage(100);
        service.startInstanceRefresh(REGION, GROUP, requested);

        reconciler.reconcile(group);

        assertEquals(List.of("i-a", "i-b", "i-1"), memberIds());
    }

    @ParameterizedTest
    @CsvSource({"600, 0, false", "0, 600, true"})
    void aManualResizeWaitsForTheCooldownOfTheGroup(int policyCooldown, int defaultCooldown, boolean refused) {
        group.setCooldownStartedAt(Instant.now());
        group.setPolicyCooldown(policyCooldown);
        group.setDefaultCooldown(defaultCooldown);

        if (refused) {
            assertRefused("ScalingActivityInProgress", "Scaling activity  is in progress and blocks this action",
                    () -> service.setDesiredCapacity(REGION, GROUP, 1, true));
        } else {
            service.setDesiredCapacity(REGION, GROUP, 1, true);
        }

        assertEquals(refused ? 2 : 1, group.getDesiredCapacity());
    }

    @Test
    void aRollbackKeepsWhatIsNotReplacedAndReplacesTheRestTheSameWay() {
        service.putAccountSetting(REGION, SETTING, "enabled");
        InstanceRefresh requested = new InstanceRefresh();
        requested.setDesiredLaunchTemplateVersion("2");
        InstanceRefresh refresh = service.startInstanceRefresh(REGION, GROUP, requested);
        reconciler.reconcile(group);
        finishLaunches();
        reconciler.reconcile(group);
        assertEquals(List.of("i-b", "i-1", "i-2"), memberIds());

        service.rollbackInstanceRefresh(REGION, GROUP);
        reconciler.reconcile(group);
        assertEquals(List.of("i-b", "i-1", "i-3"), memberIds());

        finishLaunches();
        reconciler.reconcile(group);
        assertEquals(List.of("i-b", "i-3"), memberIds());
        assertEquals("RollbackSuccessful", refresh.getStatus());
        assertEquals("1", group.getLaunchTemplateVersion());
    }

    @Test
    void theSettingIsOnePerRegionAndTakesTwoValues() {
        service.putAccountSetting(REGION, SETTING, "enabled");

        assertEquals("enabled", setting(REGION));
        assertEquals("disabled", setting("eu-west-1"));
        assertEquals("ValidationError", assertThrows(AwsException.class,
                () -> service.putAccountSetting(REGION, SETTING, "on")).getErrorCode());
        assertEquals("ValidationError", assertThrows(AwsException.class,
                () -> service.putAccountSetting(REGION, "other", "enabled")).getErrorCode());
        assertEquals("enabled", setting(REGION));
    }

    private InstanceRefresh startRefresh() {
        service.putAccountSetting(REGION, SETTING, "enabled");
        return service.startInstanceRefresh(REGION, GROUP, new InstanceRefresh());
    }

    private String setting(String region) {
        return service.describeAccountSettings(region, null, null, null).items().getFirst().value();
    }

    private void reconcileTwice() {
        reconciler.reconcile(group);
        reconciler.reconcile(group);
    }

    private List<String> memberIds() {
        return group.getInstances().stream().map(AsgInstance::getInstanceId).toList();
    }

    private long inService() {
        return group.getInstances().stream().filter(member -> "InService".equals(member.getLifecycleState())).count();
    }

    private void finishLaunches() {
        instances.values().stream().filter(instance -> "pending".equals(instance.getState().getName()))
                .forEach(instance -> instance.setState(InstanceState.running()));
    }

    /** EC2 as the group sees it: launches are pending until {@link #finishLaunches}, terminations immediate. */
    private Object answer(InvocationOnMock call) throws Throwable {
        return switch (call.getMethod().getName()) {
            case "runInstances" -> {
                String id = "i-" + (instances.size() - 1);
                instances.put(id, instance(id, InstanceState.pending(), call.getArgument(CLIENT_TOKEN)));
                yield reservation(List.of(instances.get(id)));
            }
            case "terminateInstances" -> {
                if (refuseTerminations) {
                    throw new AwsException("RequestLimitExceeded", "Request limit exceeded.", 503);
                }
                call.<List<String>>getArgument(1)
                        .forEach(id -> instances.get(id).setState(InstanceState.terminated()));
                yield List.of();
            }
            case "describeInstances" -> {
                List<String> ids = call.getArgument(1);
                yield List.of(reservation(ids.isEmpty() ? List.copyOf(instances.values())
                        : ids.stream().map(instances::get).toList()));
            }
            case "instanceContainerLiveness" -> stopped.contains(call.<String>getArgument(0))
                    ? ContainerLiveness.NOT_RUNNING : ContainerLiveness.RUNNING;
            case "describeLaunchTemplates", "describeLaunchTemplateVersions" -> List.of(template());
            default -> Mockito.RETURNS_DEFAULTS.answer(call);
        };
    }

    private static LaunchTemplate template() {
        LaunchTemplate template = new LaunchTemplate();
        template.setLaunchTemplateId("lt-web");
        template.setLatestVersionNumber("2");
        template.getData().setImageId("ami-web");
        template.getData().setInstanceType("t3.micro");
        return template;
    }

    private static Instance instance(String id, InstanceState state, String clientToken) {
        Instance instance = new Instance();
        instance.setInstanceId(id);
        instance.setState(state);
        instance.setClientToken(clientToken);
        return instance;
    }

    private static Reservation reservation(List<Instance> launched) {
        Reservation reservation = new Reservation();
        reservation.setInstances(launched);
        return reservation;
    }
}
