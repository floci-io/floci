package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2InstancePorts;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.model.Container;
import io.floci.aws.services.ecs.model.EcsLoadBalancer;
import io.floci.aws.services.ecs.model.EcsRegisteredTargets;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.EcsTaskAddress;
import io.floci.aws.services.ecs.model.NetworkBinding;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.services.elbv2.model.TargetHealth;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Bridges ECS services to ELBv2: when an ECS service declares a {@code loadBalancers}
 * block, this registrar registers each running task container as a target in the named
 * ELBv2 target group (and deregisters it when the task stops).
 * <p>
 * One-way dependency ECS → ELBv2; the ELBv2 data plane reaches the container over plain
 * TCP and never calls back into ECS, so there is no cycle.
 */
@ApplicationScoped
public class EcsLoadBalancerRegistrar {

    private static final Logger LOG = Logger.getLogger(EcsLoadBalancerRegistrar.class);
    // The ECS agent's default range for dynamic host ports on Amazon Linux.
    private static final int EPHEMERAL_PORT_MIN = 32768;
    private static final int EPHEMERAL_PORT_MAX = 60999;

    private final ElbV2Service elbV2Service;
    private final EcsContainerManager containerManager;
    // taskArn → the targets registered for it, persisted so they can be released after a restart
    private final AccountAwareStorageBackend<EcsRegisteredTargets> ledger;
    private final Ec2InstancePorts instancePorts;
    // taskArn → the container instance host ports the task holds until it stops, memory-only like the
    // task itself. Each list is immutable and replaced through compute(), which is atomic per task.
    private final Map<String, List<InstancePort>> heldInstancePorts = new ConcurrentHashMap<>();

    private record InstancePort(String accountId, String instanceId, int port, Ec2InstancePorts.Endpoint endpoint) {}

    @Inject
    public EcsLoadBalancerRegistrar(ElbV2Service elbV2Service, EcsContainerManager containerManager,
                                    StorageFactory storageFactory, Ec2InstancePorts instancePorts) {
        this.elbV2Service = elbV2Service;
        this.containerManager = containerManager;
        this.instancePorts = instancePorts;
        this.ledger = storageFactory.create("ecs", "ecs-registered-targets.json",
                new TypeReference<Map<String, EcsRegisteredTargets>>() {});
    }

    /**
     * Registers the task's load-balanced containers as ELBv2 targets. The targets are recorded
     * before they are registered, so a process killed in between still leaves a record for the
     * next run to release. A target already in its group is recorded too: its address and port
     * are the task's own container, so it reaches nothing else, and once the task stops it would
     * reach nothing or whichever container Docker hands the address to next. ECS on AWS likewise
     * deregisters a stopping task's target whoever registered it.
     */
    public void registerTask(EcsTask task, EcsServiceModel svc, String region) {
        registerTask(task, svc, null, region);
    }

    /**
     * As {@link #registerTask(EcsTask, EcsServiceModel, String)}, for a task placed on the container
     * instance backed by EC2 instance {@code ec2InstanceId}. A target group of target type
     * {@code instance} then gets the target ECS registers on AWS: the instance's id on the host port
     * the container publishes, which {@link Ec2InstancePorts} maps back to the container.
     */
    public void registerTask(EcsTask task, EcsServiceModel svc, String ec2InstanceId, String region) {
        registerTask(task, svc == null ? null : svc.getLoadBalancers(), ec2InstanceId, region);
    }

    /**
     * As {@link #registerTask(EcsTask, EcsServiceModel, String, String)}, for the load balancers
     * {@code loadBalancers} names, which are a CodeDeploy task set's when the task runs for one.
     */
    public void registerTask(EcsTask task, List<EcsLoadBalancer> loadBalancers, String ec2InstanceId,
                             String region) {
        List<EcsRegisteredTargets.Target> planned = new ArrayList<>();
        forEachTarget(task, loadBalancers, (tgArn, td, container, binding) -> {
            TargetDescription target = instanceTarget(task, region, tgArn, ec2InstanceId, td, container, binding)
                    .orElse(td);
            planned.add(new EcsRegisteredTargets.Target(tgArn, target.getId(), target.getPort()));
        });
        if (planned.isEmpty()) {
            return;
        }
        String taskArn = task.getTaskArn();
        if (taskArn != null) {
            ledger.put(taskArn, new EcsRegisteredTargets(region, List.copyOf(planned)));
        }
        List<EcsRegisteredTargets.Target> registered = new ArrayList<>();
        for (EcsRegisteredTargets.Target target : planned) {
            try {
                elbV2Service.registerTargets(region, target.targetGroupArn(), List.of(target.toDescription()));
                registered.add(target);
                LOG.infov("Registered ECS task target {0}:{1} into target group {2}",
                        target.id(), target.port(), target.targetGroupArn());
            } catch (Exception e) {
                LOG.warnv("Could not register ECS target into {0}: {1}", target.targetGroupArn(), e.getMessage());
            }
        }
        if (taskArn == null || registered.size() == planned.size()) {
            return;
        }
        // An empty record, rather than none, tells targetsHealthy the task has targets that never registered.
        ledger.put(taskArn, new EcsRegisteredTargets(region, List.copyOf(registered)));
    }

    /**
     * Deregisters the targets {@link #registerTask} recorded for the task, and no other: a task
     * with no record registered nothing, as when none of its containers had a reachable binding.
     * Only a task without an ARN, which {@link #registerTask} cannot record, falls back to the
     * targets its containers resolve to now.
     *
     * @return how long the deregistered targets drain: the longest
     *         {@code deregistration_delay.timeout_seconds} of their target groups, during which
     *         AWS keeps the task running for the requests already in flight
     */
    public Duration deregisterTask(EcsTask task, EcsServiceModel svc, String region) {
        List<Duration> drains = new ArrayList<>();
        if (task.getTaskArn() == null) {
            forEachTarget(task, svc == null ? null : svc.getLoadBalancers(),
                    (tgArn, td, container, binding) -> drains.add(deregister(region, tgArn, td)));
        } else {
            Optional<EcsRegisteredTargets> recorded = ledger.get(task.getTaskArn());
            if (recorded.isPresent()) {
                drains.addAll(deregister(recorded.get()));
                ledger.delete(task.getTaskArn());
            }
        }
        return drains.stream().max(Comparator.naturalOrder()).orElse(Duration.ZERO);
    }

    /**
     * Whether every target {@link #registerTask} recorded for the task reports {@code healthy}. A
     * task with no load-balanced container has nothing to wait for; one whose targets failed to
     * register, or whose health cannot be read, is not healthy yet.
     */
    public boolean targetsHealthy(EcsTask task) {
        Optional<EcsRegisteredTargets> recorded = task.getTaskArn() == null
                ? Optional.empty() : ledger.get(task.getTaskArn());
        if (recorded.isEmpty()) {
            return true;
        }
        List<EcsRegisteredTargets.Target> targets = recorded.get().targets();
        if (targets == null || targets.isEmpty()) {
            return false;
        }
        for (EcsRegisteredTargets.Target target : targets) {
            try {
                List<TargetHealth> health = elbV2Service.describeTargetHealth(recorded.get().region(),
                        target.targetGroupArn(), List.of(target.toDescription()));
                if (health.isEmpty() || health.stream().anyMatch(th -> !"healthy".equals(th.getState()))) {
                    return false;
                }
            } catch (Exception e) {
                LOG.warnv("Could not read the health of {0}: {1}", target.targetGroupArn(), e.getMessage());
                return false;
            }
        }
        return true;
    }

    /**
     * Deregisters every target ECS recorded for a task, in every account. Only for startup, when
     * ECS holds no task at all: task state is memory-only, so each recorded target belongs to a
     * task of a previous run whose container is gone or is being removed, and Docker is free to
     * hand its address to an unrelated container. Targets ECS did not register are never touched.
     */
    public void releaseRecordedTargets() {
        for (AccountAwareStorageBackend.AccountEntry<EcsRegisteredTargets> entry
                : ledger.scanAllAccountEntries(key -> true)) {
            RequestScopes.runAs(entry.accountId(), () -> deregister(entry.value()));
            ledger.deleteForAccount(entry.accountId(), entry.key());
            LOG.infov("Released the load balancer targets of ECS task {0} left by a previous run", entry.key());
        }
    }

    /**
     * Deregisters, from the given target groups, each target at one of a starting task's addresses
     * and ports that no ECS task recorded. The address was free until this task took it, so such a target
     * was left by a task that is gone, as one registered by a Floci version that kept no record,
     * and would now send the group's traffic to this task, which belongs to some other service.
     * A target a live task recorded stays, whichever group it is in, and so does a draining one,
     * which is deregistered already and gets no new requests.
     */
    public void evictUnrecordedTargets(EcsTask task, Collection<String> targetGroupArns,
                                       Collection<EcsTaskAddress> addresses, String region) {
        if (targetGroupArns.isEmpty() || addresses.isEmpty()) {
            return;
        }
        Set<EcsRegisteredTargets.Target> recorded = new HashSet<>();
        for (EcsRegisteredTargets entry : ledger.scan(key -> true)) {
            if (entry.targets() != null) {
                recorded.addAll(entry.targets());
            }
        }
        for (String tgArn : targetGroupArns) {
            List<TargetHealth> health;
            try {
                health = elbV2Service.describeTargetHealth(region, tgArn, null);
            } catch (Exception e) {
                // A target group deleted while a service still names it: nothing in it to evict.
                LOG.debugv("Could not list the targets of {0}: {1}", tgArn, e.getMessage());
                continue;
            }
            for (TargetHealth th : health) {
                TargetDescription td = th.getTarget();
                boolean atTaskAddress = addresses.stream().anyMatch(a -> a.matches(td.getId(), td.getPort()))
                        && !"draining".equals(th.getState());
                if (!atTaskAddress
                        || recorded.contains(new EcsRegisteredTargets.Target(tgArn, td.getId(), td.getPort()))) {
                    continue;
                }
                try {
                    elbV2Service.deregisterTargets(region, tgArn, List.of(td));
                    LOG.warnv("Deregistered stale target {0}:{1} from target group {2}: no ECS task registered it,"
                            + " and its address now belongs to ECS task {3}", td.getId(), td.getPort(), tgArn,
                            task.getTaskArn());
                } catch (Exception e) {
                    LOG.warnv("Could not deregister stale target {0}:{1} from {2}: {3}", td.getId(), td.getPort(),
                            tgArn, e.getMessage());
                }
            }
        }
    }

    private List<Duration> deregister(EcsRegisteredTargets recorded) {
        List<Duration> drains = new ArrayList<>();
        if (recorded.targets() == null) {
            return drains;
        }
        for (EcsRegisteredTargets.Target target : recorded.targets()) {
            drains.add(deregister(recorded.region(), target.targetGroupArn(), target.toDescription()));
        }
        return drains;
    }

    /** @return the target group's deregistration delay, or zero when the target could not be deregistered */
    private Duration deregister(String region, String tgArn, TargetDescription td) {
        try {
            elbV2Service.deregisterTargets(region, tgArn, List.of(td));
            LOG.infov("Deregistered ECS task target {0}:{1} from target group {2}",
                    td.getId(), td.getPort(), tgArn);
        } catch (Exception e) {
            LOG.warnv("Could not deregister ECS target from {0}: {1}", tgArn, e.getMessage());
            return Duration.ZERO;
        }
        try {
            // The delay the load balancer drains the target for, so the task stops as its target leaves the group.
            return elbV2Service.deregistrationDelay(region, tgArn);
        } catch (Exception e) {
            LOG.warnv("Not draining target group {0}: could not read its deregistration delay: {1}",
                    tgArn, e.getMessage());
            return Duration.ZERO;
        }
    }

    /**
     * The {@code instance} target for a container reached at {@code containerTarget}, when the target
     * group is of that type and the task runs on a container instance. Its port is the host port the
     * container publishes on the instance, or, when another task on the instance already holds that
     * one, as when Docker published nothing and the containers share a container port, a port from
     * the ephemeral range the ECS agent assigns dynamic host ports from.
     *
     * <p>The container's other published host ports are taken on the instance too, where free, as a
     * bridge-mode task occupies every host port it maps: a target group whose health checks name one
     * of them then reaches the container. The task holds all of them until it stops, see
     * {@link #releaseInstancePorts}.
     */
    private Optional<TargetDescription> instanceTarget(EcsTask task, String region, String tgArn,
                                                       String ec2InstanceId, TargetDescription containerTarget,
                                                       Container container, NetworkBinding binding) {
        if (ec2InstanceId == null || ec2InstanceId.isBlank() || task.getTaskArn() == null) {
            return Optional.empty();
        }
        TargetGroup group = elbV2Service.getTargetGroup(region, tgArn);
        if (group == null || !"instance".equals(group.getTargetType())) {
            return Optional.empty();
        }
        String accountId = AwsArnUtils.parse(tgArn).accountId();
        Ec2InstancePorts.Endpoint endpoint = new Ec2InstancePorts.Endpoint(containerTarget.getId(),
                containerTarget.getPort());
        AtomicReference<Integer> trafficPort = new AtomicReference<>();
        heldInstancePorts.compute(task.getTaskArn(), (taskArn, held) -> {
            List<InstancePort> ports = held == null ? new ArrayList<>() : new ArrayList<>(held);
            Integer port = heldPort(ports, ec2InstanceId, endpoint)
                    .orElseGet(() -> bindInstancePort(accountId, ec2InstanceId, binding.hostPort(), endpoint));
            if (port != null && heldPort(ports, ec2InstanceId, endpoint).isEmpty()) {
                ports.add(new InstancePort(accountId, ec2InstanceId, port, endpoint));
            }
            for (NetworkBinding other : container.getNetworkBindings()) {
                Ec2InstancePorts.Endpoint otherEndpoint = new Ec2InstancePorts.Endpoint(containerTarget.getId(),
                        EcsTaskAddress.isLoopback(containerTarget.getId()) ? other.hostPort() : other.containerPort());
                if (other.hostPort() > 0 && heldPort(ports, ec2InstanceId, otherEndpoint).isEmpty()
                        && instancePorts.bind(accountId, ec2InstanceId, other.hostPort(), otherEndpoint)) {
                    ports.add(new InstancePort(accountId, ec2InstanceId, other.hostPort(), otherEndpoint));
                }
            }
            trafficPort.set(port);
            return List.copyOf(ports);
        });
        if (trafficPort.get() == null) {
            LOG.warnv("No free host port on {0} for ECS task {1}; registering its container address instead",
                    ec2InstanceId, task.getTaskArn());
            return Optional.empty();
        }
        TargetDescription target = new TargetDescription();
        target.setId(ec2InstanceId);
        target.setPort(trafficPort.get());
        return Optional.of(target);
    }

    private static Optional<Integer> heldPort(List<InstancePort> held, String instanceId,
                                              Ec2InstancePorts.Endpoint endpoint) {
        return held.stream()
                .filter(p -> p.instanceId().equals(instanceId) && p.endpoint().equals(endpoint))
                .map(InstancePort::port)
                .findFirst();
    }

    private Integer bindInstancePort(String accountId, String instanceId, int preferred,
                                     Ec2InstancePorts.Endpoint endpoint) {
        if (preferred > 0 && instancePorts.bind(accountId, instanceId, preferred, endpoint)) {
            return preferred;
        }
        for (int port = EPHEMERAL_PORT_MIN; port <= EPHEMERAL_PORT_MAX; port++) {
            if (instancePorts.bind(accountId, instanceId, port, endpoint)) {
                return port;
            }
        }
        return null;
    }

    /**
     * Frees the container instance host ports {@link #registerTask} took for the task. Called once the
     * task is STOPPED rather than when it leaves its target groups: a draining task's containers still
     * run, so on AWS they still occupy those ports and a replacement on the same instance gets others.
     */
    public void releaseInstancePorts(String taskArn) {
        if (taskArn == null) {
            return;
        }
        List<InstancePort> held = heldInstancePorts.remove(taskArn);
        if (held == null) {
            return;
        }
        for (InstancePort port : held) {
            instancePorts.release(port.accountId(), port.instanceId(), port.port(), port.endpoint());
        }
    }

    @FunctionalInterface
    private interface TargetAction {
        void accept(String targetGroupArn, TargetDescription containerTarget, Container container,
                    NetworkBinding binding);
    }

    private void forEachTarget(EcsTask task, List<EcsLoadBalancer> loadBalancers, TargetAction action) {
        if (loadBalancers == null || loadBalancers.isEmpty()) {
            return;
        }
        if (task.getContainers() == null || task.getContainers().isEmpty()) {
            return;
        }
        for (EcsLoadBalancer lb : loadBalancers) {
            if (lb.getTargetGroupArn() == null || lb.getTargetGroupArn().isBlank()) {
                continue;
            }
            Container container = task.getContainers().stream()
                    .filter(c -> lb.getContainerName() == null
                            || lb.getContainerName().equals(c.getName()))
                    .findFirst()
                    .orElse(null);
            if (container == null || container.getNetworkBindings() == null) {
                continue;
            }
            NetworkBinding binding = container.getNetworkBindings().stream()
                    .filter(b -> lb.getContainerPort() == null
                            || lb.getContainerPort() == b.containerPort())
                    .findFirst()
                    .orElse(null);
            if (binding == null) {
                continue;
            }
            TargetDescription td = new TargetDescription();
            td.setId(containerManager.resolveContainerHost(container));
            td.setPort(EcsTaskAddress.isLoopback(td.getId()) ? binding.hostPort() : binding.containerPort());
            action.accept(lb.getTargetGroupArn(), td, container, binding);
        }
    }
}
