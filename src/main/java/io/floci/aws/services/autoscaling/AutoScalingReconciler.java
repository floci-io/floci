package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AvailabilityZoneIds;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.services.autoscaling.AutoScalingNotifications.Type;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.CapacityReservationSpecification;
import io.floci.aws.services.autoscaling.model.InstanceLaunchRequest;
import io.floci.aws.services.autoscaling.model.InstanceLaunchResult;
import io.floci.aws.services.autoscaling.model.InstanceRefresh;
import io.floci.aws.services.autoscaling.model.InstanceRefreshLaunch;
import io.floci.aws.services.autoscaling.model.InstanceRefreshReplacement;
import io.floci.aws.services.autoscaling.model.LaunchConfiguration;
import io.floci.aws.services.autoscaling.model.LaunchConfigurationBlockDeviceMapping;
import io.floci.aws.services.autoscaling.model.MixedInstancesPolicy;
import io.floci.aws.services.autoscaling.model.ScalingActivity;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2UserDataDecoder;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.elb.ElbClassicService;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.ssm.SsmCommandService;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

@ApplicationScoped
public class AutoScalingReconciler {

    private static final Logger LOG = Logger.getLogger(AutoScalingReconciler.class);
    /** The launch failures that leave something to retry once EC2 has capacity again. */
    private static final Set<String> CAPACITY_ERRORS =
            Set.of("InsufficientInstanceCapacity", "ReservationCapacityExceeded");

    /** "The actual instance count is limited to 100 instances per launch", in LaunchInstances' model. */
    private static final int MAX_INSTANCES_PER_LAUNCH = 100;

    private static final String SCALE_OUT_CAUSE = "An instance was started in response to a desired capacity change.";
    private static final String LAUNCH_ABANDONED = "The instance stopped before it came into service.";

    /** The codes DescribeLaunchTemplates raises for an explicit name or id that does not exist. */
    private static final Set<String> LAUNCH_TEMPLATE_NOT_FOUND_CODES =
            Set.of("InvalidLaunchTemplateName.NotFoundException", "InvalidLaunchTemplateId.NotFound");

    /** EC2 states in which a launch that never came up is given up on. */
    private static final Set<String> ABANDONED_LAUNCH_STATES =
            Set.of("shutting-down", "terminated", "stopping", "stopped");

    /**
     * EC2 states of an instance that is already going away. A stopped instance still exists and
     * still needs terminating, so it is not one of them.
     */
    private static final Set<String> TERMINATED_STATES = Set.of("shutting-down", "terminated");

    /** The error EC2 answers, rather than an empty list, for an instance id it has no record of. */
    private static final String INSTANCE_NOT_FOUND = "InvalidInstanceID.NotFound";

    /** The Activity StatusMessage limit (XmlStringMaxLen255). */
    private static final int STATUS_MESSAGE_MAX_LENGTH = 255;

    private final AutoScalingService asgService;
    private final Ec2Service ec2Service;
    private final ElbV2Service elbV2Service;
    private final ElbClassicService elbClassicService;
    private final SsmCommandService ssmCommandService;
    private final AutoScalingNotifications notifications;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            r -> new Thread(r, "asg-reconciler"));

    @Inject
    AutoScalingReconciler(AutoScalingService asgService, Ec2Service ec2Service,
                          ElbV2Service elbV2Service, ElbClassicService elbClassicService,
                          SsmCommandService ssmCommandService, AutoScalingNotifications notifications) {
        this.asgService = asgService;
        this.ec2Service = ec2Service;
        this.elbV2Service = elbV2Service;
        this.elbClassicService = elbClassicService;
        this.ssmCommandService = ssmCommandService;
        this.notifications = notifications;
    }

    @PostConstruct
    void start() {
        scheduler.scheduleAtFixedRate(this::reconcileAll, 5, 10, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        scheduler.shutdownNow();
    }

    void onStart(@Observes StartupEvent event) {
        LOG.debug("Auto Scaling reconciler initialized");
    }

    void reconcileAll() {
        Set<String> accountIds;
        try {
            accountIds = asgService.autoScalingGroupAccountIds();
        } catch (Exception e) {
            LOG.warnv("Could not enumerate Auto Scaling group accounts: {0}", e.getMessage());
            return;
        }
        for (String accountId : accountIds) {
            RequestScopes.runAs(accountId, () -> reconcileAccount(accountId));
        }
    }

    private void reconcileAccount(String accountId) {
        try {
            for (AutoScalingGroup asg : asgService.describeAutoScalingGroups(null, null)) {
                try {
                    reconcile(asg);
                } catch (Exception e) {
                    LOG.warnv(e, "Reconcile failed for ASG {0} in account {1}",
                            asg.getAutoScalingGroupName(), accountId);
                }
            }
        } catch (Exception e) {
            LOG.warnv("Could not reconcile Auto Scaling groups in account {0}: {1}", accountId, e.getMessage());
        }
    }

    public void reconcile(AutoScalingGroup asg) {
        // EKS owns the capacity of a managed node group's group. Its instance is the cluster's node, which
        // Auto Scaling never launches, terminates or replaces.
        if (asg.isEksManaged()) {
            return;
        }
        asgService.reconcileIfPresent(asg, () -> {
            settleStandbyMoves(asg);
            removeTerminatingInstances(asg);
            removeStaleInstances(asg);
            replaceMarkedUnhealthy(asg);
            promoteReadyInstances(asg);
            linkReplacedInstances(asg);
            retireReplacedInstances(asg);
            reconcileRefreshReplacements(asg);
            InstanceRefresh refresh = asgService.activeInstanceRefresh(asg);
            if (refresh != null && "Cancelling".equals(refresh.getStatus())) {
                // Before the group's own scale-out, whose failure must not hold the cancellation back.
                asgService.completeInstanceRefreshIfSettled(asg.getRegion(), asg.getAutoScalingGroupName());
            }

            long activeCapacity = lastingCapacity(asg);
            long reservedCapacity = reservedRefreshCapacity(asg);
            int desired = asg.getDesiredCapacity();
            if (activeCapacity + reservedCapacity < desired && !asg.getSuspendedProcesses().contains("Launch")) {
                long launches = desired - activeCapacity - reservedCapacity;
                int surplus = asgService.replacementSurplus(asg);
                if (surplus > 0) {
                    launches = Math.min(launches, desired + surplus - activeCapacity(asg));
                }
                if (launches > 0 && !scaleOut(asg, (int) launches)) {
                    return;
                }
            } else if (activeCapacity > desired && !asg.getSuspendedProcesses().contains("Terminate")) {
                scaleIn(asg, (int) (activeCapacity - desired));
            }
            if (asgService.saveAutoScalingGroupIfPresent(asg)) {
                asgService.completeInstanceRefreshIfSettled(asg.getRegion(), asg.getAutoScalingGroupName());
            }
        });
    }

    private static boolean refreshPaused(AutoScalingGroup asg) {
        return asg.getSuspendedProcesses().contains("InstanceRefresh")
                || asg.getSuspendedProcesses().contains("Launch")
                || asg.getSuspendedProcesses().contains("Terminate");
    }

    // A refresh being cancelled starts no launch, so there is nothing of it to pause.
    private static boolean refreshHeld(AutoScalingGroup asg, InstanceRefresh refresh) {
        return !"Cancelling".equals(refresh.getStatus()) && refreshPaused(asg);
    }

    private boolean pausedRefreshOwns(AutoScalingGroup asg, String instanceId) {
        InstanceRefresh refresh = asgService.activeInstanceRefresh(asg);
        boolean terminateSuspended = asg.getSuspendedProcesses().contains("Terminate");
        return refresh != null && (terminateSuspended || refreshHeld(asg, refresh)) && refresh.getReplacements() != null
                && refresh.getReplacements().stream()
                .anyMatch(replacement -> instanceId.equals(replacement.getOriginalInstanceId()));
    }

    /**
     * The active capacity without the instances that go once what replaces them is in service: those of a refresh
     * whose replacement is launched, and the unhealthy ones of a group that launches before it terminates.
     */
    private long lastingCapacity(AutoScalingGroup asg) {
        Set<String> leaving = new HashSet<>();
        asg.getInstances().stream()
                .filter(instance -> isActiveLifecycleState(instance.getLifecycleState()))
                .filter(instance -> AutoScalingService.isActiveMember(asg, instance.getReplacedBy()))
                .forEach(instance -> leaving.add(instance.getInstanceId()));
        InstanceRefresh refresh = asgService.activeInstanceRefresh(asg);
        if (refresh != null && refresh.isLaunchBeforeTerminate()) {
            refresh.getReplacements().stream()
                    .filter(replacement -> AutoScalingService.isActiveMember(asg,
                            replacement.getReplacementInstanceId()))
                    .map(InstanceRefreshReplacement::getOriginalInstanceId)
                    .filter(original -> AutoScalingService.isActiveMember(asg, original))
                    .forEach(leaving::add);
        }
        if (asgService.replacementSurplus(asg) > 0) {
            markedUnhealthy(asg).forEach(instance -> leaving.add(instance.getInstanceId()));
        }
        return activeCapacity(asg) - leaving.size();
    }

    private long reservedRefreshCapacity(AutoScalingGroup asg) {
        InstanceRefresh refresh = asgService.activeInstanceRefresh(asg);
        if (refresh == null || refresh.getReplacements() == null) {
            return 0;
        }
        return refresh.getReplacements().stream()
                .filter(replacement -> !replacement.isComplete())
                .filter(replacement -> !AutoScalingService.isActiveMember(asg, replacement.getOriginalInstanceId()))
                .filter(replacement -> asg.getInstances().stream().noneMatch(instance ->
                        instance.getInstanceId().equals(replacement.getReplacementInstanceId())
                                && isActiveLifecycleState(instance.getLifecycleState())))
                .count();
    }

    private void reconcileRefreshReplacements(AutoScalingGroup asg) {
        InstanceRefresh refresh = asgService.activeInstanceRefresh(asg);
        if (refresh == null || refresh.getReplacements() == null || refreshHeld(asg, refresh)) {
            return;
        }
        boolean cancelling = "Cancelling".equals(refresh.getStatus());
        Map<String, List<Instance>> acceptedLaunches = null;
        for (InstanceRefreshReplacement replacement : refresh.getReplacements()) {
            if (replacement.isComplete()) {
                continue;
            }
            AsgInstance launchedInstance = asg.getInstances().stream()
                    .filter(instance -> instance.getInstanceId().equals(replacement.getReplacementInstanceId()))
                    .findFirst().orElse(null);
            if (launchedInstance != null) {
                if ("InService".equals(launchedInstance.getLifecycleState())
                        && !AutoScalingService.awaitsRetirement(asg, replacement)) {
                    replacement.setPhase("Complete");
                    asgService.saveInstanceRefresh(refresh);
                }
                continue;
            }
            AsgInstance original = originalOf(asg, replacement);
            boolean inStandby = original != null
                    && AutoScalingService.STANDBY_STATES.contains(original.getLifecycleState());
            if (cancelling && original != null && isActiveLifecycleState(original.getLifecycleState())) {
                // The replacement that was in flight has left the group, so the original stays.
                replacement.setPhase("NoLongerRequired");
                asgService.saveInstanceRefresh(refresh);
                continue;
            }
            if (original != null && !inStandby && (cancelling || !hasRoomToReplace(asg, refresh, replacement))) {
                continue;
            }
            if (acceptedLaunches == null) {
                acceptedLaunches = acceptedLaunches(asg);
            }
            List<Instance> accepted = acceptedLaunches.getOrDefault(replacement.getLaunchClientToken(), List.of());
            List<Instance> existing = accepted.stream().filter(instance -> isLive(instance.getInstanceId())).toList();
            // Once cancelled, what the refresh has not launched is left to the group's desired capacity.
            if (existing.isEmpty() && (inStandby || original == null
                    && (cancelling || lastingCapacity(asg) >= asg.getDesiredCapacity()))) {
                replacement.setPhase("NoLongerRequired");
                asgService.saveInstanceRefresh(refresh);
                continue;
            }
            if (existing.isEmpty() && !accepted.isEmpty()) {
                // EC2 would answer the same token with the instance that no longer runs.
                replacement.setLaunchClientToken(UUID.randomUUID().toString());
            }
            launchReplacement(asg, refresh, replacement, existing, acceptedLaunches);
        }
    }

    private static AsgInstance originalOf(AutoScalingGroup asg, InstanceRefreshReplacement replacement) {
        return asg.getInstances().stream()
                .filter(instance -> instance.getInstanceId().equals(replacement.getOriginalInstanceId()))
                .findFirst().orElse(null);
    }

    private boolean isLive(String instanceId) {
        return ec2Service.instanceContainerLiveness(instanceId) != ContainerLiveness.NOT_RUNNING;
    }

    /** Whether the replacement of an instance that stays in service meanwhile can be launched now. */
    private boolean hasRoomToReplace(AutoScalingGroup asg, InstanceRefresh refresh,
                                     InstanceRefreshReplacement replacement) {
        // A refresh that started this way goes on, one instance at a time if nothing asks for it any more.
        int surplus = Math.max(1, asgService.refreshSurplus(asg, refresh));
        return refresh.isLaunchBeforeTerminate()
                && AutoScalingService.isActiveMember(asg, replacement.getOriginalInstanceId())
                && activeCapacity(asg) < asg.getDesiredCapacity() + surplus;
    }

    /** Notes on each original of the group's refresh the replacement that is in service for it. */
    private void linkReplacedInstances(AutoScalingGroup asg) {
        InstanceRefresh refresh = asgService.activeInstanceRefresh(asg);
        if (refresh == null || !refresh.isLaunchBeforeTerminate() || refreshHeld(asg, refresh)) {
            return;
        }
        for (InstanceRefreshReplacement replacement : refresh.getReplacements()) {
            AsgInstance original = originalOf(asg, replacement);
            if (original != null && isInService(asg, replacement.getReplacementInstanceId())) {
                original.setReplacedBy(replacement.getReplacementInstanceId());
            }
        }
    }

    /**
     * Has each instance leave whose replacement is in service and running. One whose replacement has gone, or that has
     * moved to standby, stays.
     */
    private void retireReplacedInstances(AutoScalingGroup asg) {
        if (asg.getSuspendedProcesses().contains("Terminate")) {
            return;
        }
        boolean retired = false;
        for (AsgInstance instance : asg.getInstances()) {
            String successor = instance.getReplacedBy();
            if (successor == null || "Terminating".equals(instance.getLifecycleState())) {
                continue;
            }
            if (!isActiveLifecycleState(instance.getLifecycleState())
                    || !AutoScalingService.isActiveMember(asg, successor)) {
                instance.setReplacedBy(null);
            } else if (isInService(asg, successor) && isLive(successor)) {
                instance.setLifecycleState("Terminating");
                retired = true;
            }
        }
        if (retired) {
            // Saved first, so that a stop in between still has them leave.
            asgService.saveAutoScalingGroupIfPresent(asg);
            removeTerminatingInstances(asg);
        }
    }

    private static boolean isInService(AutoScalingGroup asg, String instanceId) {
        return asg.getInstances().stream().anyMatch(instance -> instance.getInstanceId().equals(instanceId)
                && "InService".equals(instance.getLifecycleState()));
    }

    private void launchReplacement(AutoScalingGroup asg, InstanceRefresh refresh,
                                   InstanceRefreshReplacement replacement, List<Instance> existing,
                                   Map<String, List<Instance>> acceptedLaunches) {
        replacement.setPhase("AwaitingReplacement");
        asgService.saveInstanceRefresh(refresh);
        List<String> launched = launchInstances(asg, refresh, replacement, existing, acceptedLaunches);
        if (!launched.isEmpty()) {
            replacement.setReplacementInstanceId(launched.getFirst());
            replacement.setPhase("Warming");
            asgService.saveInstanceRefresh(refresh);
        }
    }

    /**
     * Takes into the group the replacements EC2 launched for its refresh that the group never recorded, as when Floci
     * stopped in between, so that stopping the refresh accounts for them. Launches nothing.
     */
    void recoverRefreshLaunches(String region, String asgName) {
        for (AutoScalingGroup asg : asgService.describeAutoScalingGroups(region, List.of(asgName))) {
            asgService.reconcileIfPresent(asg, () -> {
                InstanceRefresh refresh = asgService.activeInstanceRefresh(asg);
                if (refresh == null || refresh.getReplacements() == null) {
                    return;
                }
                Set<String> members = asg.getInstances().stream().map(AsgInstance::getInstanceId)
                        .collect(Collectors.toSet());
                List<InstanceRefreshReplacement> unrecorded = refresh.getReplacements().stream()
                        .filter(replacement -> !replacement.isComplete())
                        .filter(replacement -> refresh.isLaunchBeforeTerminate()
                                || !members.contains(replacement.getOriginalInstanceId()))
                        .filter(replacement -> replacement.getReplacementInstanceId() == null
                                || !members.contains(replacement.getReplacementInstanceId()))
                        .toList();
                if (unrecorded.isEmpty()) {
                    return;
                }
                Map<String, List<Instance>> acceptedLaunches = acceptedLaunches(asg);
                for (InstanceRefreshReplacement replacement : unrecorded) {
                    List<Instance> existing = acceptedLaunches.get(replacement.getLaunchClientToken());
                    if (existing != null) {
                        launchReplacement(asg, refresh, replacement, existing, acceptedLaunches);
                    }
                }
            });
        }
    }

    /**
     * Finishes each move into standby: the instance leaves the group's target groups and Classic load
     * balancers, then becomes Standby. A move whose instance left its transient state some other way, such
     * as being terminated or refreshed, is cancelled. A move out of standby is finished by
     * {@link #promoteReadyInstances} once the instance is running.
     */
    private void settleStandbyMoves(AutoScalingGroup asg) {
        List<AsgInstance> entering = new ArrayList<>();
        List<AsgInstance> interrupted = new ArrayList<>();
        for (AsgInstance instance : asg.getInstances()) {
            if ("EnteringStandby".equals(instance.getLifecycleState())) {
                entering.add(instance);
            } else if (instance.getStandbyActivityId() != null && !"Pending".equals(instance.getLifecycleState())) {
                interrupted.add(instance);
            }
        }
        if (entering.isEmpty() && interrupted.isEmpty()) {
            return;
        }
        if (!entering.isEmpty()) {
            List<String> instanceIds = entering.stream().map(AsgInstance::getInstanceId).toList();
            AutoScalingService.deregisterFromTargetGroups(elbV2Service, asg, instanceIds);
            AutoScalingService.deregisterFromClassicLoadBalancers(elbClassicService, asg, instanceIds);
            for (AsgInstance instance : entering) {
                instance.setLifecycleState("Standby");
                if (instance.getStandbyActivityId() != null) {
                    asgService.completeActivity(instance.getStandbyActivityId(), "Successful", null);
                    instance.setStandbyActivityId(null);
                }
            }
            LOG.infov("ASG {0}: instance(s) {1} are now in Standby", asg.getAutoScalingGroupName(), instanceIds);
        }
        asgService.cancelStandbyMoves(interrupted);
        asgService.saveAutoScalingGroupIfPresent(asg);
    }

    static long activeCapacity(AutoScalingGroup asg) {
        return asg.getInstances().stream()
                .filter(i -> {
                    String state = i.getLifecycleState();
                    return "Pending".equals(state) || "InService".equals(state);
                })
                .count();
    }

    private void promoteReadyInstances(AutoScalingGroup asg) {
        boolean changed = false;
        for (AsgInstance asgInst : asg.getInstances()) {
            if (!"Pending".equals(asgInst.getLifecycleState())) {
                continue;
            }
            try {
                List<Instance> ec2Instances = ec2Service
                        .describeInstances(asg.getRegion(), List.of(asgInst.getInstanceId()), null)
                        .stream().flatMap(r -> r.getInstances().stream()).collect(Collectors.toList());
                if (ec2Instances.isEmpty()) {
                    continue;
                }
                String ec2State = ec2Instances.get(0).getState().getName();
                if ("running".equals(ec2State)) {
                    String standbyActivityId = asgInst.getStandbyActivityId();
                    boolean returningFromStandby = standbyActivityId != null;
                    AutoScalingService.registerWithTargetGroups(elbV2Service, asg,
                            AutoScalingService.attachedTargetGroups(asg),
                            asgInst.getInstanceId(), returningFromStandby);
                    // Without this a Classic Load Balancer would stay empty, and a min_elb_capacity wait would never
                    // be satisfied.
                    AutoScalingService.registerWithClassicLoadBalancers(elbClassicService, asg,
                            AutoScalingService.attachedClassicLoadBalancers(asg), List.of(asgInst.getInstanceId()),
                            returningFromStandby);
                    asgInst.setLifecycleState("InService");
                    asgInst.setInServiceSince(Instant.now());
                    changed = true;
                    if (standbyActivityId != null) {
                        // An instance back from standby keeps the health it had there and completes its
                        // ExitStandby activity; nothing was launched.
                        asgInst.setStandbyActivityId(null);
                        asgService.completeActivity(standbyActivityId, "Successful", null);
                    } else {
                        asgInst.setHealthStatus("Healthy");
                        startCooldown(asg);
                        recordSuccess(asg, Type.LAUNCH, "Launching a new EC2 instance: " + asgInst.getInstanceId(),
                                SCALE_OUT_CAUSE, List.of(asgInst));
                    }
                    LOG.infov("ASG {0}: instance {1} is now InService",
                            asg.getAutoScalingGroupName(), asgInst.getInstanceId());
                }
            } catch (Exception e) {
                LOG.debugv("ASG {0}: could not promote instance {1}: {2}",
                        asg.getAutoScalingGroupName(), asgInst.getInstanceId(), e.getMessage());
            }
        }
        if (changed) {
            asgService.saveAutoScalingGroupIfPresent(asg);
        }
    }

    private void removeStaleInstances(AutoScalingGroup asg) {
        List<AsgInstance> staleInstances = asg.getInstances().stream()
                .filter(instance -> isStaleInstance(asg, instance))
                .collect(Collectors.toList());
        List<AsgInstance> backFromStandby = staleInstances.stream()
                .filter(instance -> instance.getStandbyActivityId() != null)
                .toList();
        if (!backFromStandby.isEmpty()) {
            replaceUnhealthy(asg, backFromStandby,
                    "an EC2 health check indicating it has been terminated or stopped");
            staleInstances.removeAll(backFromStandby);
        }
        if (staleInstances.isEmpty()) {
            return;
        }

        List<String> instanceIds = staleInstances.stream()
                .map(AsgInstance::getInstanceId)
                .collect(Collectors.toList());
        failActiveSsmInvocations(asg, instanceIds);
        AutoScalingService.deregisterFromTargetGroups(elbV2Service, asg, instanceIds);
        AutoScalingService.deregisterFromClassicLoadBalancers(elbClassicService, asg, instanceIds);
        asg.getInstances().removeIf(instance -> instanceIds.contains(instance.getInstanceId()));
        asgService.saveAutoScalingGroupIfPresent(asg);
        for (AsgInstance instance : staleInstances) {
            if ("Pending".equals(instance.getLifecycleState())) {
                String description = "Launching a new EC2 instance: " + instance.getInstanceId();
                recordFailedActivity(asg, Type.LAUNCH_ERROR, description + "  Status Reason: " + LAUNCH_ABANDONED,
                        SCALE_OUT_CAUSE, LAUNCH_ABANDONED, description, List.of(instance));
            }
        }
        List<AsgInstance> terminated = staleInstances.stream()
                .filter(instance -> !"Pending".equals(instance.getLifecycleState()))
                .toList();
        if (!terminated.isEmpty()) {
            recordSuccess(asg, Type.TERMINATE, "Removing stale EC2 instance reference(s): "
                            + terminated.stream().map(AsgInstance::getInstanceId).toList(),
                    "Persisted Auto Scaling state referenced instance containers that are no longer running.",
                    terminated);
        }
        LOG.infov("ASG {0}: removed stale instance reference(s) {1}",
                asg.getAutoScalingGroupName(), instanceIds);
    }

    /**
     * The ReplaceUnhealthy process, for InService members marked with SetInstanceHealth. It is inactive while it or
     * Terminate is suspended. Scale-in protection and a suspended HealthCheck have no say in it: AWS keeps acting on
     * custom health checks in both cases. A group that launches before it terminates keeps each until it has enough
     * healthy members in service without it.
     */
    private void replaceMarkedUnhealthy(AutoScalingGroup asg) {
        List<AsgInstance> marked = markedUnhealthy(asg);
        if (asgService.replacementSurplus(asg) > 0) {
            long inService = asg.getInstances().stream()
                    .filter(instance -> "InService".equals(instance.getLifecycleState())).count();
            long spare = Math.max(0, inService - asg.getDesiredCapacity());
            marked = marked.stream().limit(spare).toList();
        }
        if (!marked.isEmpty()) {
            replaceUnhealthy(asg, marked, "a user health-check");
        }
    }

    /** The members the ReplaceUnhealthy process is to replace: none while it, or Terminate, is suspended. */
    private static List<AsgInstance> markedUnhealthy(AutoScalingGroup asg) {
        if (asg.getSuspendedProcesses().contains("ReplaceUnhealthy")
                || asg.getSuspendedProcesses().contains("Terminate")) {
            return List.of();
        }
        return asg.getInstances().stream()
                .filter(instance -> "InService".equals(instance.getLifecycleState()))
                .filter(instance -> "Unhealthy".equals(instance.getHealthStatus()))
                .toList();
    }

    /**
     * Takes unhealthy members out of the group: each is terminated, if EC2 still has it, and leaves the group with
     * AWS's termination activity, which gives {@code reason}. The group then launches replacements up to its desired
     * capacity. A termination EC2 refuses is retried on the next pass.
     */
    private void replaceUnhealthy(AutoScalingGroup asg, List<AsgInstance> unhealthy, String reason) {
        List<String> instanceIds = unhealthy.stream().map(AsgInstance::getInstanceId).toList();
        List<String> stillThere = instanceIds.stream()
                .filter(id -> !isMissingOrTerminalEc2Instance(asg, id, TERMINATED_STATES))
                .toList();
        if (!stillThere.isEmpty()) {
            try {
                ec2Service.terminateInstances(asg.getRegion(), stillThere);
            } catch (Exception e) {
                LOG.warnv("ASG {0}: could not terminate unhealthy instance(s) {1}: {2}",
                        asg.getAutoScalingGroupName(), stillThere, e.getMessage());
                return;
            }
        }
        failActiveSsmInvocations(asg, instanceIds);
        AutoScalingService.deregisterFromTargetGroups(elbV2Service, asg, instanceIds);
        AutoScalingService.deregisterFromClassicLoadBalancers(elbClassicService, asg, instanceIds);
        asgService.cancelStandbyMoves(unhealthy);
        asg.getInstances().removeIf(instance -> instanceIds.contains(instance.getInstanceId()));
        if (!stillThere.isEmpty()) {
            asg.setPolicyCooldown(null);
            startCooldown(asg);
        }
        asgService.saveAutoScalingGroupIfPresent(asg);
        String now = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        for (AsgInstance instance : unhealthy) {
            recordSuccess(asg, Type.TERMINATE, "Terminating EC2 instance: " + instance.getInstanceId(),
                    "At " + now + " an instance was taken out of service in response to " + reason + ".",
                    List.of(instance));
        }
        LOG.infov("ASG {0}: took instance(s) {1} out of service in response to {2}",
                asg.getAutoScalingGroupName(), instanceIds, reason);
    }

    private void failActiveSsmInvocations(AutoScalingGroup asg, List<String> instanceIds) {
        if (ssmCommandService == null) {
            return;
        }
        int failed = ssmCommandService.failActiveInvocationsForInstances(
                asg.getRegion(),
                Set.copyOf(instanceIds),
                "Undeliverable");
        if (failed > 0) {
            LOG.infov("ASG {0}: marked {1} active SSM command invocation(s) failed for stale instances {2}",
                    asg.getAutoScalingGroupName(), failed, instanceIds);
        }
    }

    private boolean isStaleInstance(AutoScalingGroup asg, AsgInstance instance) {
        String lifecycleState = instance.getLifecycleState();
        if ("InService".equals(lifecycleState)) {
            return ec2Service.instanceContainerLiveness(instance.getInstanceId()) == ContainerLiveness.NOT_RUNNING;
        }
        if ("Pending".equals(lifecycleState)) {
            return isMissingOrTerminalEc2Instance(asg, instance.getInstanceId(), ABANDONED_LAUNCH_STATES);
        }
        if ("Terminating".equals(lifecycleState)) {
            return isMissingOrTerminalEc2Instance(asg, instance.getInstanceId(), TERMINATED_STATES);
        }
        return false;
    }

    /**
     * Whether EC2 has no record of the instance at all, whatever state a record would be in. Any EC2 error other than
     * {@code InvalidInstanceID.NotFound} counts as a record, so the instance is not given up on.
     */
    private boolean hasNoEc2Record(AutoScalingGroup asg, String instanceId) {
        return isMissingOrTerminalEc2Instance(asg, instanceId, Set.of());
    }

    private boolean isMissingOrTerminalEc2Instance(AutoScalingGroup asg, String instanceId,
                                                   Set<String> terminalStates) {
        try {
            List<Instance> ec2Instances = ec2Service
                    .describeInstances(asg.getRegion(), List.of(instanceId), null)
                    .stream()
                    .flatMap(r -> r.getInstances().stream())
                    .collect(Collectors.toList());
            if (ec2Instances.isEmpty()) {
                return true;
            }
            String state = ec2Instances.getFirst().getState() != null
                    ? ec2Instances.getFirst().getState().getName()
                    : null;
            return state != null && terminalStates.contains(state);
        }
        catch (Exception e) {
            if (e instanceof AwsException aws && INSTANCE_NOT_FOUND.equals(aws.getErrorCode())) {
                return true;
            }
            LOG.debugv("ASG {0}: keeping instance {1} during stale check: {2}",
                    asg.getAutoScalingGroupName(), instanceId, e.getMessage());
            return false;
        }
    }

    private void removeTerminatingInstances(AutoScalingGroup asg) {
        List<AsgInstance> terminatingInstances = asg.getInstances().stream()
                .filter(instance -> "Terminating".equals(instance.getLifecycleState()))
                .filter(instance -> !pausedRefreshOwns(asg, instance.getInstanceId()))
                .collect(Collectors.toList());
        if (terminatingInstances.isEmpty()) {
            return;
        }

        // A terminating instance whose EC2 record is already gone is not a failure: it is pruned as stale by
        // removeStaleInstances in this same pass. It stays out of the batch, which EC2 would stop at its id.
        List<String> instanceIds = terminatingInstances.stream()
                .map(AsgInstance::getInstanceId)
                .filter(id -> !hasNoEc2Record(asg, id))
                .collect(Collectors.toList());
        if (instanceIds.isEmpty()) {
            return;
        }
        try {
            ec2Service.terminateInstances(asg.getRegion(), instanceIds);
        } catch (Exception e) {
            LOG.warnv("ASG {0}: failed to terminate refreshing instances {1}: {2}",
                    asg.getAutoScalingGroupName(), instanceIds, e.getMessage());
            // Only real failures are recorded, not an instance that is going away or has gone in the meantime.
            List<String> stillPresent = instanceIds.stream()
                    .filter(id -> !isMissingOrTerminalEc2Instance(asg, id, TERMINATED_STATES))
                    .toList();
            if (!stillPresent.isEmpty()) {
                recordFailedActivity(asg, Type.TERMINATE_ERROR,
                        "Terminating EC2 instance(s) for refresh: " + stillPresent,
                        "An instance refresh requested replacement of active instances.", e,
                        withIds(terminatingInstances, stillPresent));
            }
            return;
        }

        AutoScalingService.deregisterFromTargetGroups(elbV2Service, asg, instanceIds);
        AutoScalingService.deregisterFromClassicLoadBalancers(elbClassicService, asg, instanceIds);
        asg.getInstances().removeIf(instance -> instanceIds.contains(instance.getInstanceId()));
        asg.setPolicyCooldown(null);
        startCooldown(asg);
        asgService.saveAutoScalingGroupIfPresent(asg);
        recordSuccess(asg, Type.TERMINATE, "Terminating EC2 instance(s) for refresh: " + instanceIds,
                "An instance refresh requested replacement of active instances.",
                withIds(terminatingInstances, instanceIds));
        LOG.infov("ASG {0}: terminated instance(s) for refresh {1}",
                asg.getAutoScalingGroupName(), instanceIds);
    }

    private static boolean isActiveLifecycleState(String state) {
        return "Pending".equals(state) || "InService".equals(state);
    }

    private boolean scaleOut(AutoScalingGroup asg, int count) {
        LaunchSource launchSource = resolveLaunchSource(asg);
        if (launchSource == null) {
            LOG.warnv("ASG {0}: no launch source found, cannot scale out", asg.getAutoScalingGroupName());
            return true;
        }
        LOG.infov("ASG {0}: scaling out by {1}", asg.getAutoScalingGroupName(), count);
        List<String> launchedInstanceIds = new ArrayList<>();
        RuntimeException launchFailure = null;
        try {
            List<LaunchPlacement> placements = new ArrayList<>(launchPlacements(asg));
            for (int index = 0; index < count; index++) {
                LaunchPlacement placement = leastPopulatedPlacement(asg, placements);
                List<Instance> launched = launchInstance(asg, launchSource, placement, false, null, null,
                        List.of(), launchedInstanceIds, false);
                takeAddresses(placements, placement, launched.size());
            }
        } catch (RuntimeException e) {
            launchFailure = e;
        }
        // Preserve successful allocations even if a later single-instance launch fails.
        if (!launchedInstanceIds.isEmpty()) {
            try {
                preserveScaleOutAllocations(asg, launchedInstanceIds);
            } catch (RuntimeException persistenceFailure) {
                if (launchFailure != null) {
                    launchFailure.addSuppressed(persistenceFailure);
                    throw launchFailure;
                }
                throw persistenceFailure;
            }
        }
        if (launchFailure instanceof AwsException) {
            recordFailedLaunch(asg, launchFailure);
            return false;
        }
        if (launchFailure != null) {
            throw launchFailure;
        }
        return true;
    }

    private void recordFailedLaunch(AutoScalingGroup asg, RuntimeException launchFailure) {
        String description = "Launching a new EC2 instance.";
        String message = statusMessage(launchFailure, " Launching EC2 instance failed.");
        recordFailedActivity(asg, Type.LAUNCH_ERROR, description + "  Status Reason: " + message,
                SCALE_OUT_CAUSE, message, description, List.of());
    }

    /**
     * Launches what a LaunchInstances request asks for right away, where it asks for it, and raises the group's
     * desired capacity by what was launched. A launch EC2 refuses is reported in the result, not thrown.
     * {@code beforeLaunching} runs once the request is accepted. A repeat with the same {@code launchTokens} takes
     * over the instances EC2 already launched under them, as after a request that was cut short.
     */
    InstanceLaunchResult launchRequested(String region, InstanceLaunchRequest request, Instant requestedAt,
                                         IntFunction<String> launchTokens, Runnable beforeLaunching) {
        return asgService.withGroup(region, request.autoScalingGroupName(), asg -> {
            requireLaunchableGroup(asg);
            List<LaunchPlacement> placements = new ArrayList<>(requestedPlacements(asg, request));
            int requested = request.requestedCapacity();
            int count = Math.min(requested, MAX_INSTANCES_PER_LAUNCH);
            Map<String, List<Instance>> accepted = acceptedLaunches(asg);
            Set<String> members = asg.getInstances().stream().map(AsgInstance::getInstanceId)
                    .collect(Collectors.toSet());
            // What an earlier attempt added to the group is in its desired capacity already.
            int counted = (int) IntStream.range(0, count).mapToObj(launchTokens)
                    .flatMap(token -> accepted.getOrDefault(token, List.of()).stream())
                    .filter(instance -> members.contains(instance.getInstanceId())).count();
            // A group whose capacity is only filled up to its maximum could not keep what is launched above it.
            AutoScalingService.requireDesiredCapacityWithinBounds(asg,
                    (int) Math.min(Integer.MAX_VALUE, (long) asg.getDesiredCapacity() + requested - counted),
                    "To launch " + requested + " instances");
            LaunchSource launchSource = resolveLaunchSource(asg);
            if (launchSource == null) {
                throw new AwsException("ValidationError", "The launch template of Auto Scaling group "
                        + asg.getAutoScalingGroupName() + " does not exist.", 400);
            }
            beforeLaunching.run();
            boolean spot = buysOnlySpot(asg);
            List<Instance> launched = new ArrayList<>();
            List<String> launchedInstanceIds = new ArrayList<>();
            LaunchPlacement placement = placements.getFirst();
            RuntimeException launchFailure = null;
            try {
                for (int index = 0; index < count; index++) {
                    String token = launchTokens.apply(index);
                    List<Instance> existing = accepted.getOrDefault(token, List.of());
                    if (existing.isEmpty() && asg.getSuspendedProcesses().contains("Launch")) {
                        throw new AwsException("ValidationError", "The Launch process of the Auto Scaling group is "
                                + "suspended, so no instance was added.", 400);
                    }
                    placement = leastPopulatedPlacement(asg, placements);
                    launched.addAll(launchInstance(asg, launchSource, placement, spot, token, null, existing,
                            launchedInstanceIds, false));
                    if (existing.isEmpty()) {
                        takeAddresses(placements, placement, 1);
                    }
                }
            } catch (RuntimeException e) {
                launchFailure = e;
            }
            AwsException refusal = launchFailure instanceof AwsException refused ? refused : null;
            boolean retried = refusal != null && "retry-with-group-configuration".equals(request.retryStrategy())
                    && CAPACITY_ERRORS.contains(refusal.getErrorCode());
            AutoScalingService.resize(asg,
                    asg.getDesiredCapacity() + (retried ? count : launched.size()) - counted, null);
            try {
                preserveScaleOutAllocations(asg, launchedInstanceIds);
            } catch (RuntimeException persistenceFailure) {
                if (launchFailure == null) {
                    throw persistenceFailure;
                }
                launchFailure.addSuppressed(persistenceFailure);
                throw launchFailure;
            }
            if (launchFailure == null) {
                return new InstanceLaunchResult(request, requestedAt, launchedInstances(launched), List.of());
            }
            if (refusal == null) {
                throw launchFailure;
            }
            recordFailedLaunch(asg, refusal);
            InstanceLaunchResult.Placed failed = placed(launchSource.instanceType(), spot, placement.subnetId(),
                    placement.availabilityZone(), zoneId(region, placement.availabilityZone()));
            return new InstanceLaunchResult(request, requestedAt, launchedInstances(launched),
                    List.of(new InstanceLaunchResult.Failed(failed, refusal.getErrorCode(), refusal.getMessage())));
        });
    }

    private static void requireLaunchableGroup(AutoScalingGroup asg) {
        if (asg.getLaunchConfigurationName() != null) {
            throw new AwsException("ValidationError", "Auto Scaling group " + asg.getAutoScalingGroupName()
                    + " must use a launch template in order to use this API", 400);
        }
        Integer onDemandPercentage = onDemandPercentage(asg);
        if (onDemandPercentage != null && onDemandPercentage != 0 && onDemandPercentage != 100) {
            throw new AwsException("ValidationError", "Your MixedInstancesPolicy must use a single market option in "
                    + "order to use this API 0 your OnDemandPercentageAboveBaseCapacity must be either 0 or 100", 400);
        }
    }

    private static boolean buysOnlySpot(AutoScalingGroup asg) {
        Integer onDemandPercentage = onDemandPercentage(asg);
        return onDemandPercentage != null && onDemandPercentage == 0;
    }

    private static Integer onDemandPercentage(AutoScalingGroup asg) {
        MixedInstancesPolicy policy = asg.getMixedInstancesPolicy();
        return policy == null || policy.getInstancesDistribution() == null ? null
                : policy.getInstancesDistribution().getOnDemandPercentageAboveBaseCapacity();
    }

    /** The group's placements the request names, refused when it names one the group does not have, or none of several. */
    private List<LaunchPlacement> requestedPlacements(AutoScalingGroup asg, InstanceLaunchRequest request) {
        List<String> subnets = request.subnetIds();
        boolean byId = !request.availabilityZoneIds().isEmpty();
        if (byId && !request.availabilityZones().isEmpty()) {
            throw new AwsException("ValidationError",
                    "You cannot specify both AvailabilityZones and AvailabilityZoneIds in the same request", 400);
        }
        for (String subnet : subnets) {
            if (!asg.getSubnetIds().contains(subnet)) {
                throw new AwsException("ValidationError", "Unrecognized Subnet: " + subnet
                        + ". The subnets on the Auto Scaling Group are: " + String.join(", ", asg.getSubnetIds()), 400);
            }
        }
        UnaryOperator<String> asRequested = zone -> byId ? zoneId(asg.getRegion(), zone) : zone;
        List<LaunchPlacement> placements = launchPlacements(asg);
        List<String> groupZones = placements.stream().map(LaunchPlacement::availabilityZone).filter(Objects::nonNull)
                .map(asRequested).distinct().toList();
        List<String> zones = byId ? request.availabilityZoneIds() : request.availabilityZones();
        for (String zone : zones) {
            if (!groupZones.contains(zone)) {
                throw new AwsException("ValidationError", "Unrecognized Availability Zone: " + zone
                        + ". The zones on the Auto Scaling Group are: " + String.join(", ", groupZones), 400);
            }
        }
        if (zones.isEmpty() && subnets.isEmpty() && groupZones.size() > 1) {
            throw new AwsException("ValidationError",
                    "You must specify 1 of either AvailabilityZones, AvailabilityZoneIds, or Subnets", 400);
        }
        List<LaunchPlacement> requested = placements.stream()
                .filter(placement -> subnets.isEmpty() || subnets.contains(placement.subnetId()))
                .filter(placement -> zones.isEmpty() || zones.contains(
                        asRequested.apply(placement.availabilityZone())))
                .toList();
        if (requested.isEmpty()) {
            throw new AwsException("ValidationError", "The availability zones of the specified subnets and the Auto "
                    + "Scaling group do not match", 400);
        }
        return requested;
    }

    private static List<InstanceLaunchResult.Launched> launchedInstances(List<Instance> launched) {
        Map<InstanceLaunchResult.Placed, List<String>> instanceIds = new LinkedHashMap<>();
        for (Instance instance : launched) {
            String zone = instance.getPlacement() == null ? null : instance.getPlacement().getAvailabilityZone();
            InstanceLaunchResult.Placed placed = placed(instance.getInstanceType(), instance.isSpot(),
                    instance.getSubnetId(), zone, zoneId(instance.getRegion(), zone));
            instanceIds.computeIfAbsent(placed, ignored -> new ArrayList<>()).add(instance.getInstanceId());
        }
        return instanceIds.entrySet().stream()
                .map(entry -> new InstanceLaunchResult.Launched(entry.getKey(), entry.getValue())).toList();
    }

    private static InstanceLaunchResult.Placed placed(String instanceType, boolean spot, String subnetId, String zone,
                                                      String zoneId) {
        return new InstanceLaunchResult.Placed(instanceType, spot ? "spot" : "on-demand", subnetId, zone, zoneId);
    }

    private static String zoneId(String region, String zone) {
        return zone == null ? null : AvailabilityZoneIds.forZoneName(region, zone);
    }

    private void preserveScaleOutAllocations(AutoScalingGroup asg, List<String> launchedInstanceIds) {
        RuntimeException saveFailure = null;
        try {
            if (asgService.saveAutoScalingGroupIfPresent(asg)) {
                return;
            }
        } catch (RuntimeException e) {
            saveFailure = e;
        }
        try {
            ec2Service.terminateInstances(asg.getRegion(), launchedInstanceIds);
            asg.getInstances().removeIf(instance -> launchedInstanceIds.contains(instance.getInstanceId()));
        } catch (RuntimeException cleanupFailure) {
            if (saveFailure == null) {
                throw cleanupFailure;
            }
            saveFailure.addSuppressed(cleanupFailure);
        }
        if (saveFailure != null) {
            throw saveFailure;
        }
    }

    private Map<String, List<Instance>> acceptedLaunches(AutoScalingGroup asg) {
        return ec2Service.describeInstances(asg.getRegion(), List.of(), null).stream()
                .flatMap(result -> result.getInstances().stream())
                .filter(instance -> instance.getClientToken() != null)
                .filter(instance -> instance.getState() != null
                        && !ABANDONED_LAUNCH_STATES.contains(instance.getState().getName()))
                .collect(Collectors.groupingBy(Instance::getClientToken));
    }

    private List<String> launchInstances(AutoScalingGroup asg, InstanceRefresh refresh,
                                         InstanceRefreshReplacement replacement, List<Instance> existing,
                                         Map<String, List<Instance>> acceptedLaunches) {
        String clientToken = replacement.getLaunchClientToken();
        LaunchSource launchSource = existing.isEmpty() ? resolveLaunchSource(asg) : null;
        if (existing.isEmpty() && launchSource == null) {
            LOG.warnv("ASG {0}: no launch source found, cannot scale out", asg.getAutoScalingGroupName());
            return List.of();
        }
        List<String> launchedInstanceIds = new ArrayList<>();
        LaunchPlacement placement = existing.isEmpty() ? leastPopulatedPlacement(asg, launchPlacements(asg)) : null;
        InstanceRefreshLaunch metadata = replacement.getLaunch();
        if (existing.isEmpty()) {
            metadata = new InstanceRefreshLaunch(launchSource.launchConfigurationName(),
                    launchSource.launchTemplateId(), launchSource.launchTemplateName(),
                    launchSource.launchTemplateVersion(), launchSource.instanceType(), placement.availabilityZone());
            replacement.setLaunch(metadata);
            asgService.saveInstanceRefresh(refresh);
        }
        List<Instance> launched = launchInstance(asg, launchSource, placement, false, clientToken, metadata,
                existing, launchedInstanceIds, true);
        if (!launched.isEmpty()) {
            acceptedLaunches.put(clientToken, launched);
            preserveScaleOutAllocations(asg, launchedInstanceIds);
        }
        // Cleanup after a removed group releases these allocations rather than publishing ownership.
        launchedInstanceIds.removeIf(id -> asg.getInstances().stream()
                .noneMatch(instance -> id.equals(instance.getInstanceId())));
        return launchedInstanceIds;
    }

    private Reservation launchWithGroupCapacity(AutoScalingGroup asg, LaunchSource launchSource,
                                                 LaunchPlacement placement, boolean spot, String clientToken) {
        CapacityReservationSpecification groupSpecification = asg.getCapacityReservationSpecification();
        AutoScalingService.validateCapacityReservationSpecification(groupSpecification);
        String preference = groupSpecification == null ? null
                : groupSpecification.getCapacityReservationPreference();
        if (preference == null || "default".equals(preference)) {
            return launchWithCapacity(asg, launchSource, placement, spot, clientToken,
                    launchSource.capacityReservationSpecification());
        }
        LaunchTemplateData.CapacityReservationSpecification specification =
                new LaunchTemplateData.CapacityReservationSpecification();
        if (!"none".equals(preference)) {
            specification.setCapacityReservationTarget(capacityTarget(groupSpecification,
                    launchSource.capacityReservationSpecification()));
        }
        boolean fallback = "capacity-reservations-first".equals(preference);
        specification.setCapacityReservationPreference(fallback
                ? specification.getCapacityReservationTarget() == null ? "open" : "capacity-reservations-only"
                : preference);
        try {
            return launchWithCapacity(asg, launchSource, placement, spot, clientToken, specification);
        } catch (AwsException failure) {
            if (!fallback || !CAPACITY_ERRORS.contains(failure.getErrorCode())) {
                throw failure;
            }
            specification.setCapacityReservationPreference("none");
            specification.setCapacityReservationTarget(null);
            return launchWithCapacity(asg, launchSource, placement, spot, clientToken, specification);
        }
    }

    private static LaunchTemplateData.CapacityReservationTarget capacityTarget(
            CapacityReservationSpecification groupSpecification,
            LaunchTemplateData.CapacityReservationSpecification templateSpecification) {
        if (!groupSpecification.hasTarget()) {
            return templateSpecification == null ? null : templateSpecification.getCapacityReservationTarget();
        }
        LaunchTemplateData.CapacityReservationTarget target = new LaunchTemplateData.CapacityReservationTarget();
        if (!groupSpecification.getCapacityReservationIds().isEmpty()) {
            target.setCapacityReservationId(groupSpecification.getCapacityReservationIds().getFirst());
        } else {
            target.setCapacityReservationResourceGroupArn(
                    groupSpecification.getCapacityReservationResourceGroupArns().getFirst());
        }
        return target;
    }

    private Reservation launchWithCapacity(AutoScalingGroup asg, LaunchSource launchSource,
                                           LaunchPlacement placement, boolean spot, String clientToken,
                                           LaunchTemplateData.CapacityReservationSpecification capacitySpecification) {
        String launchZone = Ec2Service.isModelledAvailabilityZone(asg.getRegion(), placement.availabilityZone())
                ? placement.availabilityZone() : null;
        return ec2Service.runInstances(
                asg.getRegion(), launchSource.imageId(), launchSource.instanceType(), 1, 1,
                launchSource.keyName(), launchSource.securityGroupIds(), placement.subnetId(), clientToken,
                AutoScalingService.propagatedInstanceTags(asg, launchSource.instanceTags()), launchSource.userData(),
                launchSource.launchConfigurationName() == null ? launchSource.iamInstanceProfile()
                        : asgService.resolveLaunchConfigurationProfile(launchSource.iamInstanceProfile()),
                launchSource.associatePublicIpAddress(), null, 0, launchZone, launchSource.metadataOptions(), null,
                launchSource.encodedUserData() != null ? launchSource.encodedUserData()
                        : encodeLegacyUserData(launchSource.userData()),
                false, null, null, launchSource.blockDeviceMappings(), spot, null,
                capacitySpecification);
    }

    private List<Instance> launchInstance(AutoScalingGroup asg, LaunchSource launchSource,
                                          LaunchPlacement placement, boolean spot, String clientToken,
                                          InstanceRefreshLaunch metadata, List<Instance> existing,
                                          List<String> launchedInstanceIds, boolean refreshLaunch) {
        List<Instance> instances = existing;
        if (instances.isEmpty()) {
            Reservation reservation;
            try {
                reservation = launchWithGroupCapacity(asg, launchSource, placement, spot, clientToken);
            } catch (RuntimeException launchFailure) {
                if (!refreshLaunch) {
                    throw launchFailure;
                }
                recordFailedActivity(asg, Type.LAUNCH_ERROR, "Launching a replacement EC2 instance.",
                        "An instance refresh requested replacement of active instances.", launchFailure, List.of());
                return List.of();
            }
            instances = reservation.getInstances();
        }
        for (Instance instance : instances) {
            launchedInstanceIds.add(instance.getInstanceId());
        }
        for (Instance ec2Inst : instances) {
            if (asg.getInstances().stream().anyMatch(instance ->
                    instance.getInstanceId().equals(ec2Inst.getInstanceId()))) {
                continue;
            }
            AsgInstance asgInst = new AsgInstance();
            asgInst.setInstanceId(ec2Inst.getInstanceId());
            asgInst.setLifecycleState("Pending");
            asgInst.setHealthStatus("Healthy");
            if (metadata != null) {
                asgInst.setAvailabilityZone(metadata.availabilityZone() != null ? metadata.availabilityZone()
                        : ec2Inst.getPlacement() != null ? ec2Inst.getPlacement().getAvailabilityZone() : null);
                asgInst.setLaunchConfigurationName(metadata.launchConfigurationName());
                asgInst.setLaunchTemplateId(metadata.launchTemplateId());
                asgInst.setLaunchTemplateName(metadata.launchTemplateName());
                asgInst.setLaunchTemplateVersion(metadata.launchTemplateVersion());
                asgInst.setInstanceType(metadata.instanceType());
            } else if (launchSource != null) {
                asgInst.setAvailabilityZone(placement.subnetId() == null && placement.availabilityZone() != null
                        ? placement.availabilityZone() : ec2Inst.getPlacement() != null
                        ? ec2Inst.getPlacement().getAvailabilityZone() : placement.availabilityZone());
                asgInst.setLaunchConfigurationName(launchSource.launchConfigurationName());
                asgInst.setLaunchTemplateId(launchSource.launchTemplateId());
                asgInst.setLaunchTemplateName(launchSource.launchTemplateName());
                asgInst.setLaunchTemplateVersion(launchSource.launchTemplateVersion());
                asgInst.setInstanceType(launchSource.instanceType());
            } else {
                // Older accepted attempts have no saved source identity; retain actual EC2 metadata.
                asgInst.setInstanceType(ec2Inst.getInstanceType());
                if (ec2Inst.getPlacement() != null) {
                    asgInst.setAvailabilityZone(ec2Inst.getPlacement().getAvailabilityZone());
                }
            }
            asg.getInstances().add(asgInst);
            LOG.infov("ASG {0}: launched instance {1} (Pending)", asg.getAutoScalingGroupName(), ec2Inst.getInstanceId());
        }
        return instances;
    }

    private List<LaunchPlacement> launchPlacements(AutoScalingGroup asg) {
        if (!asg.getSubnetIds().isEmpty()) {
            Map<String, Subnet> subnets = ec2Service.describeSubnets(asg.getRegion(), asg.getSubnetIds(), Map.of())
                    .stream().collect(Collectors.toMap(Subnet::getSubnetId, subnet -> subnet));
            List<LaunchPlacement> placements = new ArrayList<>();
            for (String id : asg.getSubnetIds()) {
                Subnet subnet = subnets.get(id);
                if (subnet == null) {
                    throw new AwsException("InvalidSubnetID.NotFound", "The subnet ID '" + id + "' does not exist", 400);
                }
                // Subnets remain authoritative when an update leaves older zone metadata behind.
                placements.add(new LaunchPlacement(id, subnet.getAvailabilityZone(), subnet.getAvailableIpAddressCount(),
                        subnet.getCidrBlock() != null && !subnet.getCidrBlock().isBlank()));
            }
            return placements;
        }
        if (!asg.getAvailabilityZones().isEmpty()) {
            return asg.getAvailabilityZones().stream().map(zone -> new LaunchPlacement(null, zone, 0, false)).toList();
        }
        return List.of(new LaunchPlacement(null, null, 0, false));
    }

    /** Counts the addresses a launch took from its subnet, so the next one is placed by what is left. */
    private static void takeAddresses(List<LaunchPlacement> placements, LaunchPlacement placement, int count) {
        if (placement.subnetId() != null) {
            placements.set(placements.indexOf(placement), new LaunchPlacement(placement.subnetId(),
                    placement.availabilityZone(), Math.max(0, placement.availableIpAddresses() - count),
                    placement.requiresIpv4Address()));
        }
    }

    private LaunchPlacement leastPopulatedPlacement(AutoScalingGroup asg, List<LaunchPlacement> placements) {
        Map<String, Long> zoneCounts = new LinkedHashMap<>();
        for (LaunchPlacement placement : placements) {
            zoneCounts.putIfAbsent(placement.availabilityZone(), 0L);
        }
        for (AsgInstance instance : asg.getInstances()) {
            if (!isActiveLifecycleState(instance.getLifecycleState())) {
                continue;
            }
            Instance actual = asg.getSubnetIds().isEmpty() ? null
                    : ec2Service.getInstance(asg.getRegion(), instance.getInstanceId()).orElse(null);
            String zone = actual != null && actual.getPlacement() != null
                    ? actual.getPlacement().getAvailabilityZone() : instance.getAvailabilityZone();
            if (zoneCounts.containsKey(zone)) {
                zoneCounts.compute(zone, (ignored, count) -> count + 1);
            }
        }
        Comparator<LaunchPlacement> preference = Comparator
                .comparingLong((LaunchPlacement placement) -> zoneCounts.get(placement.availabilityZone()))
                .thenComparing(Comparator.comparingInt(LaunchPlacement::availableIpAddresses).reversed());
        return placements.stream()
                .filter(placement -> !placement.requiresIpv4Address() || placement.availableIpAddresses() > 0)
                .min(preference)
                .orElseGet(() -> placements.stream().min(preference).orElseThrow());
    }

    private record LaunchPlacement(String subnetId, String availabilityZone, int availableIpAddresses,
                                   boolean requiresIpv4Address) {}

    private void scaleIn(AutoScalingGroup asg, int count) {
        List<AsgInstance> candidates = asg.getInstances().stream()
                .filter(i -> "InService".equals(i.getLifecycleState()))
                .filter(i -> !i.isProtectedFromScaleIn())
                .collect(Collectors.toList());

        List<AsgInstance> toTerminate = candidates.subList(0, Math.min(count, candidates.size()));
        if (toTerminate.isEmpty()) {
            return;
        }
        LOG.infov("ASG {0}: scaling in {1} instance(s)", asg.getAutoScalingGroupName(), toTerminate.size());

        List<String> instanceIds = toTerminate.stream()
                .map(AsgInstance::getInstanceId)
                .collect(Collectors.toList());

        try {
            ec2Service.terminateInstances(asg.getRegion(), instanceIds);
        } catch (Exception e) {
            LOG.warnv("ASG {0}: failed to terminate instances {1}: {2}",
                    asg.getAutoScalingGroupName(), instanceIds, e.getMessage());
            recordFailedActivity(asg, Type.TERMINATE_ERROR, "Terminating EC2 instance(s): " + instanceIds,
                    "An instance was terminated in response to a desired capacity change.", e, toTerminate);
            return;
        }

        AutoScalingService.deregisterFromTargetGroups(elbV2Service, asg, instanceIds);
        AutoScalingService.deregisterFromClassicLoadBalancers(elbClassicService, asg, instanceIds);

        asg.getInstances().removeIf(i -> instanceIds.contains(i.getInstanceId()));
        startCooldown(asg);
        asgService.saveAutoScalingGroupIfPresent(asg);
        recordSuccess(asg, Type.TERMINATE, "Terminating EC2 instance(s): " + instanceIds,
                "An instance was terminated in response to a desired capacity change.", toTerminate);
    }

    private static List<AsgInstance> withIds(List<AsgInstance> instances, List<String> instanceIds) {
        return instances.stream().filter(instance -> instanceIds.contains(instance.getInstanceId())).toList();
    }

    /** A cooldown runs from the end of the last launch or termination. Called before the group is saved. */
    private static void startCooldown(AutoScalingGroup asg) {
        asg.setCooldownStartedAt(Instant.now());
    }

    private void recordSuccess(AutoScalingGroup asg, Type type, String description, String cause,
                               List<AsgInstance> instances) {
        notifications.send(asg, type, asgService.recordActivity(asg.getRegion(), asg.getAutoScalingGroupName(),
                description, cause, "Successful"), instances);
    }

    /**
     * Records a failed scaling activity with the error text, matching AWS (100% progress and a
     * {@code StatusMessage}). A failure that repeats on a later pass with the same error, because
     * scaling keeps failing, is not recorded again: the latest activity with the same
     * description already records it, whatever other activities were recorded after it. A
     * different error is recorded and sent to the group's topics, so the history carries the current reason.
     */
    private void recordFailedActivity(AutoScalingGroup asg, Type type, String description, String cause,
                                      Exception failure, List<AsgInstance> instances) {
        recordFailedActivity(asg, type, description, cause, statusMessage(failure, ""), description, instances);
    }

    private void recordFailedActivity(AutoScalingGroup asg, Type type, String description, String cause,
                                      String statusMessage, String descriptionPrefix,
                                      List<AsgInstance> instances) {
        ScalingActivity previous = asgService.describeScalingActivities(asg.getRegion(), asg.getAutoScalingGroupName())
                .stream()
                .filter(activity -> activity.getDescription() != null
                        && activity.getDescription().startsWith(descriptionPrefix))
                .findFirst()
                .orElse(null);
        if (previous != null && "Failed".equals(previous.getStatusCode())
                && statusMessage.equals(previous.getStatusMessage())) {
            return;
        }
        ScalingActivity activity = asgService.recordActivity(asg.getRegion(), asg.getAutoScalingGroupName(),
                description, cause, "Failed");
        asgService.completeActivity(activity.getActivityId(), "Failed", statusMessage);
        notifications.send(asg, type, activity, instances);
    }

    private static String statusMessage(Exception failure, String suffix) {
        String message = failure.getMessage() != null && !failure.getMessage().isBlank()
                ? failure.getMessage()
                : failure.getClass().getSimpleName();
        int maxLength = STATUS_MESSAGE_MAX_LENGTH - suffix.length();
        if (message.length() <= maxLength) {
            return message + suffix;
        }
        int end = Character.isHighSurrogate(message.charAt(maxLength - 1)) ? maxLength - 1 : maxLength;
        return message.substring(0, end) + suffix;
    }


    private LaunchSource resolveLaunchSource(AutoScalingGroup asg) {
        LaunchConfiguration lc = resolveLaunchConfiguration(asg);
        if (lc != null) {
            String userData = lc.getUserData();
            if (Boolean.TRUE.equals(lc.getUserDataBase64Encoded())) {
                try {
                    userData = Ec2UserDataDecoder.decode(userData);
                } catch (AwsException e) {
                    LOG.warnv("ASG {0}: cannot decode user data for launch configuration {1}: {2}",
                            asg.getAutoScalingGroupName(), lc.getLaunchConfigurationName(), e.getMessage());
                    return null;
                }
            }
            return new LaunchSource(
                    lc.getLaunchConfigurationName(),
                    lc.getImageId(),
                    lc.getInstanceType(),
                    lc.getKeyName(),
                    lc.getSecurityGroups(),
                    List.of(),
                    userData,
                    Boolean.TRUE.equals(lc.getUserDataBase64Encoded()) ? lc.getUserData() : null,
                    lc.getIamInstanceProfile(),
                    null,
                    null,
                    null,
                    // Forwarded as-is: an explicit false has to beat a public
                    // subnet's MapPublicIpOnLaunch, and only null means
                    // "fall back to the subnet default".
                    lc.getAssociatePublicIpAddress(),
                    launchConfigurationBlockDevices(lc), lc.getMetadataOptions(), null);
        }

        LaunchTemplate launchTemplate = resolveLaunchTemplate(asg);
        if (launchTemplate != null) {
            LaunchTemplate version = ec2Service.describeLaunchTemplateVersions(
                    asg.getRegion(),
                    launchTemplate.getLaunchTemplateId(),
                    null,
                    AutoScalingService.launchTemplateVersionSelector(asg.getLaunchTemplateVersion()))
                    .getFirst();
            String resolvedVersion = version.getLatestVersionNumber() != null
                    ? version.getLatestVersionNumber()
                    : asg.getLaunchTemplateVersion();
            return new LaunchSource(
                    null,
                    version.getData().getImageId(),
                    version.getData().getInstanceType(),
                    version.getData().getKeyName(),
                    version.getData().effectiveSecurityGroupIds(),
                    version.getData().getInstanceTags(),
                    Ec2UserDataDecoder.decodeIfMissing(
                            version.getData().getUserData(), version.getData().getEncodedUserData()),
                    version.getData().getEncodedUserData(),
                    ec2Service.iamInstanceProfileArn(version.getData()),
                    asg.getLaunchTemplateId(),
                    asg.getLaunchTemplateName(),
                    resolvedVersion,
                    version.getData().effectiveAssociatePublicIpAddress(),
                    version.getData().getBlockDeviceMappings(), version.getData().getMetadataOptions(),
                    version.getData().getCapacityReservationSpecification());
        }

        MixedInstancesPolicy.LaunchTemplateSpecification specification =
                mixedInstancesLaunchTemplateSpecification(asg);
        if (specification != null) {
            LaunchTemplate mixedLaunchTemplate = resolveMixedInstancesLaunchTemplate(asg, specification);
            if (mixedLaunchTemplate != null) {
                LaunchTemplate version = ec2Service.describeLaunchTemplateVersions(
                        asg.getRegion(),
                        mixedLaunchTemplate.getLaunchTemplateId(),
                        null,
                        AutoScalingService.launchTemplateVersionSelector(specification.getVersion()))
                        .getFirst();
                String resolvedVersion = version.getLatestVersionNumber() != null
                        ? version.getLatestVersionNumber()
                        : specification.getVersion();
                String instanceType = mixedInstancesInstanceType(asg, version);
                return new LaunchSource(
                        null,
                        version.getData().getImageId(),
                        instanceType,
                        version.getData().getKeyName(),
                        version.getData().effectiveSecurityGroupIds(),
                        version.getData().getInstanceTags(),
                        Ec2UserDataDecoder.decodeIfMissing(
                                version.getData().getUserData(), version.getData().getEncodedUserData()),
                        version.getData().getEncodedUserData(),
                        ec2Service.iamInstanceProfileArn(version.getData()),
                        specification.getLaunchTemplateId() == null
                                ? mixedLaunchTemplate.getLaunchTemplateId()
                                : specification.getLaunchTemplateId(),
                        specification.getLaunchTemplateName(),
                        resolvedVersion,
                        version.getData().effectiveAssociatePublicIpAddress(),
                        version.getData().getBlockDeviceMappings(), version.getData().getMetadataOptions(),
                    version.getData().getCapacityReservationSpecification());
            }
        }

        return null;
    }

    /**
     * A launch configuration's block device mappings in the shape RunInstances takes. Auto Scaling
     * marks a suppressed device with a Boolean {@code NoDevice}, EC2 with an empty string.
     */
    private static List<LaunchTemplateData.BlockDeviceMapping> launchConfigurationBlockDevices(
            LaunchConfiguration configuration) {
        List<LaunchTemplateData.BlockDeviceMapping> mappings = new ArrayList<>();
        if (configuration.getBlockDeviceMappings() == null) {
            return mappings;
        }
        for (LaunchConfigurationBlockDeviceMapping source : configuration.getBlockDeviceMappings()) {
            LaunchTemplateData.BlockDeviceMapping mapping = new LaunchTemplateData.BlockDeviceMapping();
            mapping.setDeviceName(source.getDeviceName());
            mapping.setVirtualName(source.getVirtualName());
            mapping.setNoDevice(Boolean.TRUE.equals(source.getNoDevice()) ? "" : null);
            LaunchConfigurationBlockDeviceMapping.Ebs sourceEbs = source.getEbs();
            if (sourceEbs != null) {
                LaunchTemplateData.Ebs ebs = new LaunchTemplateData.Ebs();
                ebs.setSnapshotId(sourceEbs.getSnapshotId());
                ebs.setVolumeSize(sourceEbs.getVolumeSize());
                ebs.setVolumeType(sourceEbs.getVolumeType());
                ebs.setDeleteOnTermination(!Boolean.FALSE.equals(sourceEbs.getDeleteOnTermination()));
                ebs.setIops(sourceEbs.getIops());
                ebs.setThroughput(sourceEbs.getThroughput());
                ebs.setEncrypted(sourceEbs.getEncrypted());
                mapping.setEbs(ebs);
            }
            mappings.add(mapping);
        }
        return mappings;
    }

    private static String encodeLegacyUserData(String userData) {
        return userData == null ? null : Base64.getEncoder().encodeToString(userData.getBytes(StandardCharsets.UTF_8));
    }

    private LaunchConfiguration resolveLaunchConfiguration(AutoScalingGroup asg) {
        String lcName = asg.getLaunchConfigurationName();
        if (lcName == null || lcName.isBlank()) {
            return null;
        }
        List<LaunchConfiguration> lcs = asgService.describeLaunchConfigurations(
                asg.getRegion(), List.of(lcName));
        return lcs.isEmpty() ? null : lcs.get(0);
    }

    private LaunchTemplate resolveLaunchTemplate(AutoScalingGroup asg) {
        String ltId = asg.getLaunchTemplateId();
        String ltName = asg.getLaunchTemplateName();
        if ((ltId == null || ltId.isBlank()) && (ltName == null || ltName.isBlank())) {
            return null;
        }
        return lookupLaunchTemplate(asg, ltId, ltName);
    }

    /**
     * The launch template a group points at, or null when it is gone. DescribeLaunchTemplates
     * reports an explicitly requested name or id that does not exist as an error, which must not
     * abort a reconcile pass: a group whose template was deleted simply has nothing to launch from.
     * Only those NotFound codes read as "gone"; any other failure propagates rather than quietly
     * skipping the group's scaling.
     */
    private LaunchTemplate lookupLaunchTemplate(AutoScalingGroup asg, String ltId, String ltName) {
        try {
            List<LaunchTemplate> launchTemplates = ec2Service.describeLaunchTemplates(
                    asg.getRegion(),
                    ltId == null || ltId.isBlank() ? List.of() : List.of(ltId),
                    ltName == null || ltName.isBlank() ? List.of() : List.of(ltName),
                    Map.of());
            return launchTemplates.isEmpty() ? null : launchTemplates.get(0);
        } catch (AwsException e) {
            if (!LAUNCH_TEMPLATE_NOT_FOUND_CODES.contains(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("ASG {0}: launch template {1} is gone: {2}",
                    asg.getAutoScalingGroupName(),
                    ltId == null || ltId.isBlank() ? ltName : ltId,
                    e.getMessage());
            return null;
        }
    }

    private MixedInstancesPolicy.LaunchTemplateSpecification mixedInstancesLaunchTemplateSpecification(
            AutoScalingGroup asg) {
        MixedInstancesPolicy policy = asg.getMixedInstancesPolicy();
        if (policy == null || policy.getLaunchTemplate() == null) {
            return null;
        }
        MixedInstancesPolicy.LaunchTemplateSpecification specification =
                policy.getLaunchTemplate().getLaunchTemplateSpecification();
        if (specification == null) {
            return null;
        }
        String ltId = specification.getLaunchTemplateId();
        String ltName = specification.getLaunchTemplateName();
        if ((ltId == null || ltId.isBlank()) && (ltName == null || ltName.isBlank())) {
            return null;
        }
        return specification;
    }

    private LaunchTemplate resolveMixedInstancesLaunchTemplate(
            AutoScalingGroup asg, MixedInstancesPolicy.LaunchTemplateSpecification specification) {
        return lookupLaunchTemplate(
                asg, specification.getLaunchTemplateId(), specification.getLaunchTemplateName());
    }

    private String mixedInstancesInstanceType(AutoScalingGroup asg, LaunchTemplate version) {
        MixedInstancesPolicy policy = asg.getMixedInstancesPolicy();
        if (policy != null && policy.getLaunchTemplate() != null) {
            List<MixedInstancesPolicy.LaunchTemplateOverride> overrides =
                    policy.getLaunchTemplate().getOverrides();
            if (overrides != null) {
                for (MixedInstancesPolicy.LaunchTemplateOverride override : overrides) {
                    if (override.getInstanceType() != null && !override.getInstanceType().isBlank()) {
                        return override.getInstanceType();
                    }
                }
            }
        }
        return version.getData().getInstanceType();
    }

    private record LaunchSource(
            String launchConfigurationName,
            String imageId,
            String instanceType,
            String keyName,
            List<String> securityGroupIds,
            List<Tag> instanceTags,
            String userData,
            String encodedUserData,
            String iamInstanceProfile,
            String launchTemplateId,
            String launchTemplateName,
            String launchTemplateVersion,
            Boolean associatePublicIpAddress,
            List<LaunchTemplateData.BlockDeviceMapping> blockDeviceMappings,
            LaunchTemplateData.MetadataOptions metadataOptions,
            LaunchTemplateData.CapacityReservationSpecification capacityReservationSpecification) {}

    // Override for describeAutoScalingGroups with null region (all regions)
    // The service only filters by region when non-null; null means all.
    // We add a bridge here to avoid changing the service signature.
}
