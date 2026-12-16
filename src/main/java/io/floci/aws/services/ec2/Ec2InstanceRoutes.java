package io.floci.aws.services.ec2;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.net.VpcRoutes;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * Gives each running EC2 instance the routes of its subnet's route table whose target is a running instance, a
 * network interface of one, or an active VPC peering connection (through its {@link VpcPeeringRouters router}),
 * programmed in the instance's network namespace, as EKS does for a cluster's server container. A route through an
 * instance that isn't running, or to a connection without a router, is a blackhole, as AWS keeps it.
 *
 * <p>Each program reconciles: it reads the instance's routes as they are when it runs and brings the namespace to
 * them, deleting those of Floci's it no longer has, so programs need no record of what an earlier one did and converge
 * whatever order they run in. Floci's routes carry their own routing protocol number
 * ({@value VpcRoutes#ROUTE_PROTOCOL}), which is how the namespace itself tells them from the guest's. An instance is programmed when its namespace comes up
 * (launch, before user data runs; start; reboot; restore after Floci restarts), and every running instance of a VPC
 * when a route or an association of the VPC changes, or when an instance of it, which a route may go through, comes
 * up or goes.
 *
 * <p>Instances of a VPC none of whose tables has had a route to an instance, a network interface or a peering
 * connection since Floci started are left alone: their namespaces hold none of Floci's routes, so nothing runs for them.
 */
final class Ec2InstanceRoutes implements VpcRouteTableListener, Ec2ContainerManager.NamespaceListener {

    private static final Logger LOG = Logger.getLogger(Ec2InstanceRoutes.class);

    private static final int TIMEOUT_SECONDS = 30;

    private final Ec2Service ec2;
    private final Ec2ContainerManager containers;
    private final BooleanSupplier enabled;
    /**
     * One program per instance at a time, so a later one, which read later state, finishes last; per instance, so a
     * launch never waits on another instance's program.
     */
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    /** The VPCs ({@code account/region/vpc}) that have had a programmable route since Floci started. */
    private final Set<String> routedVpcs = ConcurrentHashMap.newKeySet();
    /** Instances an update is queued for; a change that finds one queued leaves it to that update. */
    private final Set<String> queued = ConcurrentHashMap.newKeySet();
    /** Instances whose queued program runs even with no route due: restored ones, which may hold Floci's routes. */
    private final Set<String> reconcile = ConcurrentHashMap.newKeySet();
    /** The instances and destinations told their route to a peering connection is a blackhole under enforcement. */
    private final Set<String> warnedUnderEnforcement = ConcurrentHashMap.newKeySet();
    /**
     * The routes each running instance's namespace holds from Floci: those its last program that succeeded, since the
     * namespace came up, reported it set, with the namespace they were set in. A program forgets them before it runs.
     */
    private final Map<String, Programmed> programmed = new ConcurrentHashMap<>();
    /**
     * The namespace each instance runs in now, numbered from {@link #namespaceNumbers}: a stop, a termination or a
     * reboot numbers it again, so a program that ran in the namespace before, even one whose result comes back after,
     * counts for none.
     */
    private final Map<String, Long> namespaces = new ConcurrentHashMap<>();
    private final AtomicLong namespaceNumbers = new AtomicLong();

    /** The routes a program reported it set in the namespace numbered {@code namespace}. */
    private record Programmed(long namespace, List<VpcRoutes.Entry> routes) {}
    /** Started by the first update, so a service that never has one starts no thread. */
    private ExecutorService updates;
    private boolean closed;

    Ec2InstanceRoutes(Ec2Service ec2, Ec2ContainerManager containers, BooleanSupplier enabled) {
        this.ec2 = ec2;
        this.containers = containers;
        this.enabled = enabled;
    }

    /**
     * Programs {@code instance}, whose namespace has just come up, then the other instances of its VPC. A namespace
     * that may hold Floci's routes from before (a firewall helper's) is reconciled even with no route due.
     */
    @Override
    public void namespaceReady(Instance instance, boolean mayHoldRoutes) {
        if (!enabled.getAsBoolean() || instance.getInstanceId() == null) {
            return;
        }
        program(instance, mayHoldRoutes);
        updateVpc(instance.getOwnerId(), instance.getRegion(), instance.getVpcId(), instance.getInstanceId());
    }

    /** Programs the other instances of {@code instance}'s VPC, which no longer route through it. */
    @Override
    public void namespaceGone(Instance instance) {
        newNamespace(instance);
        if (instance.getState() != null && "terminated".equals(instance.getState().getName())) {
            locks.remove(instance.getInstanceId());
            namespaces.remove(instance.getInstanceId());
            programmed.remove(instance.getInstanceId());
            warnedUnderEnforcement.removeIf(key -> key.startsWith(instance.getInstanceId() + " "));
        }
        if (!enabled.getAsBoolean() || instance.getInstanceId() == null) {
            return;
        }
        updateVpc(instance.getOwnerId(), instance.getRegion(), instance.getVpcId(), instance.getInstanceId());
    }

    /** Forgets the routes {@code instance}'s namespace held, as its container restarts into a new one. */
    @Override
    public void namespaceRestarting(Instance instance) {
        newNamespace(instance);
    }

    /** Numbers {@code instance}'s namespace again, as the one it ran in is gone, and forgets its routes. */
    private void newNamespace(Instance instance) {
        if (instance.getInstanceId() != null) {
            namespaces.put(instance.getInstanceId(), namespaceNumbers.incrementAndGet());
            programmed.remove(instance.getInstanceId());
        }
    }

    private long namespaceOf(String instanceId) {
        return namespaces.computeIfAbsent(instanceId, id -> namespaceNumbers.incrementAndGet());
    }

    /**
     * Queues a program of {@code instance}, whose namespace Floci didn't see come up, as after Floci restarts, then of
     * the other instances of its VPC, which may have read its address from before. Its namespace may hold Floci's
     * routes from before, so it is programmed even with none due.
     */
    void restored(Instance instance) {
        if (!enabled.getAsBoolean() || instance.getInstanceId() == null) {
            return;
        }
        reconcile.add(instance.getInstanceId());
        queue(instance);
        updateVpc(instance.getOwnerId(), instance.getRegion(), instance.getVpcId(), instance.getInstanceId());
    }

    /** Programs every running instance of {@code vpcId}, as a target its routes go through changed. */
    void vpcChanged(String accountId, String region, String vpcId) {
        if (enabled.getAsBoolean()) {
            updateVpc(accountId, region, vpcId, null);
        }
    }

    /** Forgets the VPCs that had routes, as Floci's state is reset. */
    void clear() {
        routedVpcs.clear();
        programmed.clear();
        namespaces.clear();
        warnedUnderEnforcement.clear();
    }

    /** Waits until the updates queued so far have run; for tests. */
    void awaitUpdates() throws Exception {
        updates().submit(() -> { }).get(60, TimeUnit.SECONDS);
    }

    /** Stops the update thread; no update runs after. */
    synchronized void close() {
        closed = true;
        if (updates != null) {
            updates.shutdownNow();
        }
    }

    private synchronized ExecutorService updates() {
        if (closed) {
            throw new RejectedExecutionException("EC2 instance route updates are stopped");
        }
        if (updates == null) {
            updates = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "ec2-instance-routes");
                thread.setDaemon(true);
                return thread;
            });
        }
        return updates;
    }

    private static String vpcKey(Instance instance) {
        return instance.getOwnerId() + "/" + instance.getRegion() + "/" + instance.getVpcId();
    }

    @Override
    public void onRouteTableUpdated(String region, RouteTable routeTable) {
        if (!enabled.getAsBoolean() || routeTable == null || routeTable.getVpcId() == null) {
            return;
        }
        // A changed association can move a subnet to another table, the main one included, so every instance of
        // the VPC is programmed again.
        updateVpc(routeTable.getOwnerId(), region, routeTable.getVpcId(), null);
    }

    /** Queues a program of every running instance of {@code vpcId} but {@code exceptInstanceId}. */
    private void updateVpc(String accountId, String region, String vpcId, String exceptInstanceId) {
        if (vpcId == null || region == null) {
            return;
        }
        for (Instance instance : ec2.runningInstancesInVpc(accountId, region, vpcId)) {
            if (!instance.getInstanceId().equals(exceptInstanceId)) {
                queue(instance);
            }
        }
    }

    private void queue(Instance instance) {
        String instanceId = instance.getInstanceId();
        String owner = instance.getOwnerId();
        if (!queued.add(instanceId)) {
            return;
        }
        try {
            updates().execute(() -> {
                queued.remove(instanceId);
                // As it is when the update runs, not when it was queued.
                Instance current = ec2.findInstanceById(owner, instanceId);
                boolean forced = reconcile.remove(instanceId);
                if (current != null) {
                    program(current, forced);
                }
            });
        } catch (RejectedExecutionException e) {
            queued.remove(instanceId);
            LOG.warnv("Could not update the routes of EC2 instance {0}: {1}", instanceId, e.getMessage());
        }
    }

    /**
     * Brings {@code instance}'s namespace to its routes as they are now, if it is running.
     *
     * @param force whether to run even with no route due in a VPC that hasn't had any, as for a namespace that may
     *     hold Floci's routes from before Floci restarted
     */
    private void program(Instance instance, boolean force) {
        String instanceId = instance.getInstanceId();
        synchronized (locks.computeIfAbsent(instanceId, id -> new Object())) {
            if (instance.getState() == null || !"running".equals(instance.getState().getName())) {
                return;
            }
            // Until this run reports what it set, the namespace holds none of Floci's routes it can be sure of.
            programmed.remove(instanceId);
            long namespace = namespaceOf(instanceId);
            List<VpcRoutes.Entry> routes;
            try {
                routes = RequestScopes.callAs(instance.getOwnerId(), instance.getRegion(), () -> routesOf(instance));
            } catch (RuntimeException e) {
                LOG.warnv("Could not read the routes of EC2 instance {0}: {1}", instanceId, e.getMessage());
                return;
            }
            String vpc = vpcKey(instance);
            if (routes.isEmpty() && !force && !routedVpcs.contains(vpc)) {
                return;
            }
            if (!routes.isEmpty()) {
                routedVpcs.add(vpc);
            }
            Optional<ContainerExec.Result> result;
            try {
                result = containers.runInNetworkNamespace(instance,
                        VpcRoutes.script(routes, containers.flociHosts(instance)), TIMEOUT_SECONDS);
            } catch (RuntimeException e) {
                LOG.warnv("Could not program the routes of EC2 instance {0}: {1}", instanceId, e.getMessage());
                return;
            }
            if (result.isEmpty()) {
                return;
            }
            if (result.get().exitCode() != 0 || result.get().timedOut()) {
                LOG.warnv("Could not program the routes of EC2 instance {0}: {1}", instanceId,
                        result.get().timedOut() ? "timed out" : result.get().summary());
                return;
            }
            String raw = result.get().stdout() + "\n" + result.get().stderr();
            programmed.put(instanceId, new Programmed(namespace, VpcRoutes.setBy(routes, raw)));
            String output = VpcRoutes.unsetReports(raw);
            if (!output.isEmpty()) {
                // A destination with a route that isn't Floci's (the guest's, or a connected subnet's) is left as is.
                LOG.infov("Programming the routes of EC2 instance {0}: {1}", instanceId, output);
            }
            LOG.debugv("Programmed {0} VPC route(s) for EC2 instance {1}", routes.size(), instanceId);
        }
    }

    /**
     * The routes a running {@code instance}'s namespace holds from Floci: those its last program that succeeded, since
     * the namespace came up, reported it set (none while a program runs, after one failed, or before the first). Not
     * the routes its table gives it: one a program skipped, left out or kept as the guest's own isn't among them.
     */
    Optional<List<VpcRoutes.Entry>> programmedRoutesOf(Instance instance) {
        if (!enabled.getAsBoolean() || instance.getInstanceId() == null || instance.getState() == null
                || !"running".equals(instance.getState().getName())) {
            return Optional.empty();
        }
        Programmed last = programmed.get(instance.getInstanceId());
        Long namespace = namespaces.get(instance.getInstanceId());
        return Optional.of(last != null && namespace != null && last.namespace() == namespace
                ? last.routes() : List.of());
    }

    /**
     * The routes of {@code instance}'s subnet's table that it can be given ({@link #subnetRoutes}), but none through
     * itself; a route to a peering connection or a transit gateway is a blackhole under security group enforcement.
     */
    List<VpcRoutes.Entry> routesOf(Instance instance) {
        if (instance.getVpcId() == null || instance.getSubnetId() == null) {
            return List.of();
        }
        return subnetRoutes(ec2, "EC2 instance " + instance.getInstanceId(), instance.getOwnerId(),
                        instance.getRegion(), instance.getVpcId(), instance.getSubnetId()).stream()
                .filter(entry -> !instance.getInstanceId().equals(entry.targetInstanceId()))
                .map(entry -> entry.tunnel() && ec2.isSecurityGroupEnforcementEnabled()
                        ? unsupportedUnderEnforcement(instance, entry) : entry)
                .toList();
    }

    /**
     * The routes of {@code subnetId}'s table that a namespace in it can be given. One through an instance that isn't
     * running, a detached interface or a target that is gone is a blackhole, as on AWS: the traffic is dropped, not
     * sent around a stopped firewall or NAT instance by another route. No link-local one; one covering an address the
     * namespace reaches Floci at is left out by {@link VpcRoutes#script}, which resolves those addresses as the
     * namespace does.
     *
     * @param programmedFor what the routes are for, for the log
     */
    static List<VpcRoutes.Entry> subnetRoutes(Ec2Service ec2, String programmedFor, String accountId, String region,
                                              String vpcId, String subnetId) {
        List<RouteTable> tables = ec2.describeRouteTables(accountId, region, List.of(),
                Map.of("vpc-id", List.of(vpcId)));
        List<RouteTable> applicable = VpcRoutes.applicableTables(vpcId, List.of(subnetId), tables);
        return VpcRoutes.resolve(programmedFor, accountId, region, applicable, ec2, true).stream()
                .filter(entry -> VpcRoutes.notLinkLocal(programmedFor, entry))
                .map(entry -> entry.gatewayIp() == null || entry.targetInstanceId() == null
                        || isRunning(ec2, accountId, entry.targetInstanceId())
                        ? entry : new VpcRoutes.Entry(entry.destinationCidrBlock(), null, entry.targetInstanceId()))
                .toList();
    }

    /**
     * A route to a peering connection as a blackhole, for an instance whose security group firewall would check the
     * tunnel's packets, from its router's address, against its groups: not supported yet, so dropped, and logged once.
     */
    private VpcRoutes.Entry unsupportedUnderEnforcement(Instance instance, VpcRoutes.Entry entry) {
        if (warnedUnderEnforcement.add(instance.getInstanceId() + " " + entry.destinationCidrBlock() + " "
                + entry.gatewayIp())) {
            LOG.warnv("The route {0} of EC2 instance {1} to a VPC peering connection or a transit gateway (router "
                    + "{2}) is a blackhole: their routers don't route to instances under security group enforcement "
                    + "yet",
                    entry.destinationCidrBlock(), instance.getInstanceId(), entry.gatewayIp());
        }
        return new VpcRoutes.Entry(entry.destinationCidrBlock(), null, null);
    }

    private static boolean isRunning(Ec2Service ec2, String accountId, String instanceId) {
        Instance target = ec2.findInstanceById(accountId, instanceId);
        return target != null && target.getState() != null && "running".equals(target.getState().getName());
    }

}
