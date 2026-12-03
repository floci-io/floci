package io.floci.aws.services.ec2;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.net.Cidr4;
import io.floci.aws.services.ec2.net.VpcRoutes;
import org.jboss.logging.Logger;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * Gives each running EC2 instance the routes of its subnet's route table whose target is a running instance or a
 * network interface of one, programmed in the instance's network namespace, as EKS does for a cluster's server
 * container. A route through an instance that isn't running is left out, as AWS blackholes it.
 *
 * <p>Each program reconciles: it reads the instance's routes as they are when it runs and brings the namespace to
 * them, deleting those of Floci's it no longer has, so programs need no record of what an earlier one did and converge
 * whatever order they run in. Floci's routes carry their own routing protocol number ({@value #ROUTE_PROTOCOL}), which
 * is how the namespace itself tells them from the guest's. An instance is programmed when its namespace comes up
 * (launch, before user data runs; start; reboot; restore after Floci restarts), and every running instance of a VPC
 * when a route or an association of the VPC changes, or when an instance of it, which a route may go through, comes
 * up or goes.
 *
 * <p>Instances of a VPC none of whose tables has had a route to an instance or a network interface since Floci
 * started are left alone: their namespaces hold none of Floci's routes, so nothing runs for them.
 */
final class Ec2InstanceRoutes implements VpcRouteTableListener, Ec2ContainerManager.NamespaceListener {

    private static final Logger LOG = Logger.getLogger(Ec2InstanceRoutes.class);

    /** The {@code proto} of every route Floci programs: unassigned in iproute2's {@code rt_protos}. */
    static final int ROUTE_PROTOCOL = 252;
    private static final int TIMEOUT_SECONDS = 30;
    private static final Cidr4 LINK_LOCAL = Cidr4.parse("169.254.0.0/16").orElseThrow();
    /** A host name or IPv4 address, nothing a shell would read otherwise. */
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9.-]+");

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
        if (instance.getState() != null && "terminated".equals(instance.getState().getName())) {
            locks.remove(instance.getInstanceId());
        }
        if (!enabled.getAsBoolean() || instance.getInstanceId() == null) {
            return;
        }
        updateVpc(instance.getOwnerId(), instance.getRegion(), instance.getVpcId(), instance.getInstanceId());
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
                result = containers.runInNetworkNamespace(instance, script(routes, containers.flociHosts(instance)),
                        TIMEOUT_SECONDS);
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
            String output = (result.get().stdout() + "\n" + result.get().stderr()).trim();
            if (!output.isEmpty()) {
                // A destination with a route that isn't Floci's (the guest's, or a connected subnet's) is left as is.
                LOG.infov("Programming the routes of EC2 instance {0}: {1}", instanceId, output);
            }
            LOG.debugv("Programmed {0} VPC route(s) for EC2 instance {1}", routes.size(), instanceId);
        }
    }

    /**
     * The routes of {@code instance}'s subnet's table that it can be given. One through an instance that isn't running,
     * a detached interface or a target that is gone is a blackhole, as on AWS: the traffic is dropped, not sent
     * around a stopped firewall or NAT instance by another route. None through itself, nor a link-local one; one
     * covering an address the instance reaches Floci at is left out by {@link #script}, which resolves those addresses
     * as the instance does.
     */
    List<VpcRoutes.Entry> routesOf(Instance instance) {
        if (instance.getVpcId() == null || instance.getSubnetId() == null) {
            return List.of();
        }
        List<RouteTable> tables = ec2.describeRouteTables(instance.getOwnerId(), instance.getRegion(), List.of(),
                Map.of("vpc-id", List.of(instance.getVpcId())));
        List<RouteTable> applicable = VpcRoutes.applicableTables(instance.getVpcId(),
                List.of(instance.getSubnetId()), tables);
        return VpcRoutes.resolve("EC2 instance " + instance.getInstanceId(), instance.getOwnerId(),
                        instance.getRegion(), applicable, ec2, true).stream()
                .filter(entry -> notLinkLocal(instance, entry))
                .filter(entry -> !instance.getInstanceId().equals(entry.targetInstanceId()))
                .map(entry -> entry.gatewayIp() == null || entry.targetInstanceId() == null
                        || isRunning(instance.getOwnerId(), entry.targetInstanceId())
                        ? entry : new VpcRoutes.Entry(entry.destinationCidrBlock(), null, entry.targetInstanceId()))
                .toList();
    }

    private static boolean notLinkLocal(Instance instance, VpcRoutes.Entry entry) {
        Optional<Cidr4> destination = Cidr4.parse(entry.destinationCidrBlock());
        if (destination.isEmpty()) {
            return false;
        }
        if (destination.get().overlaps(LINK_LOCAL)) {
            LOG.warnv("Left out the route {0} of EC2 instance {1}: it is link-local, where the instance reaches its "
                    + "metadata", entry.destinationCidrBlock(), instance.getInstanceId());
            return false;
        }
        return true;
    }

    private boolean isRunning(String accountId, String instanceId) {
        Instance target = ec2.findInstanceById(accountId, instanceId);
        return target != null && target.getState() != null && "running".equals(target.getState().getName());
    }

    /**
     * The {@code sh} script that brings a namespace to {@code routes}, run in that namespace.
     *
     * <p>First it resolves {@code flociHosts}, the names the instance reaches Floci at (its metadata endpoint, its AWS
     * endpoint), as the instance does: the runner shares its namespace, hosts file and resolver. Those addresses and
     * the namespace's default gateway are where the instance's metadata and AWS requests, role credentials among
     * them, go, which on AWS no route table can redirect: a route covering one of them is left out and reported. A
     * name that doesn't resolve fails the script closed: Floci's routes through a gateway are deleted and none is set;
     * its blackholes, which only drop traffic, are kept and those due are set.
     *
     * <p>Then Floci's routes that aren't among the ones left are deleted, and each of those is added or replaced (a
     * blackhole, an entry without a gateway, as {@code ip route replace blackhole}),
     * unless the namespace has a route to that destination that isn't Floci's (the guest's own, or the connected
     * route of a subnet it is on), which is kept and reported. A route that can't be set is reported and the others
     * still are; the script then exits non-zero.
     */
    static String script(List<VpcRoutes.Entry> routes, Collection<String> flociHosts) {
        StringBuilder script = new StringBuilder();
        // Failing closed removes what could redirect traffic, Floci's routes through a gateway, and keeps and sets the
        // blackholes: they only drop traffic, which is what they are there for.
        StringBuilder failClosed = new StringBuilder("ip -4 route show proto " + ROUTE_PROTOCOL
                + " | while read -r type destination rest; do [ \"$type\" = blackhole ]"
                + " || ip route del \"$type\" proto " + ROUTE_PROTOCOL + "; done\n");
        for (VpcRoutes.Entry route : routes) {
            Optional<Cidr4> destination = Cidr4.parse(route.destinationCidrBlock());
            if (route.gatewayIp() == null && destination.isPresent()) {
                failClosed.append("ip route replace blackhole ").append(destination.get()).append(" proto ")
                        .append(ROUTE_PROTOCOL).append('\n');
            }
        }
        failClosed.append("exit 3\n");
        script.append("status=0\nfloci=''\n");
        for (String host : flociHosts) {
            if (!HOST.matcher(host).matches()) {
                // Not a name this script can quote: as unresolvable.
                return script.append("echo 'an address of Floci is not a host name: only blackholes programmed' >&2\n")
                        .append(failClosed).toString();
            }
            script.append("addresses=$(getent ahostsv4 '").append(host).append("' | awk '{print $1}' | sort -u)\n")
                    .append("if [ -z \"$addresses\" ]; then\n")
                    .append("  echo 'could not resolve ").append(host)
                    .append(", where the instance reaches Floci: only blackholes programmed' >&2\n")
                    .append(failClosed.toString().replaceAll("(?m)^(?=.)", "  "))
                    .append("fi\n")
                    .append("floci=\"$floci $addresses\"\n");
        }
        script.append("floci=\"$floci $(ip -4 route show default | awk '{print $3}')\"\n")
                .append("covers() {\n")
                .append("  echo $floci | awk -v cidr=\"$1\" 'function n(a, p) { split(a, p, \".\");")
                .append(" return ((p[1] * 256 + p[2]) * 256 + p[3]) * 256 + p[4] }\n")
                .append("    { split(cidr, c, \"/\"); base = n(c[1]); size = 2 ^ (32 - c[2]);")
                .append(" for (i = 1; i <= NF; i++) { x = n($i); if (x >= base && x < base + size) found = 1 } }\n")
                .append("    END { exit !found }'\n")
                .append("}\n")
                .append("keep=' '\n");
        StringBuilder replace = new StringBuilder();
        for (VpcRoutes.Entry route : routes) {
            Optional<Cidr4> destination = Cidr4.parse(route.destinationCidrBlock());
            boolean blackhole = route.gatewayIp() == null;
            if (destination.isEmpty() || (!blackhole && !VpcRoutes.isValidIpv4Address(route.gatewayIp()))) {
                continue;
            }
            String via = blackhole ? "blackhole" : "via " + route.gatewayIp();
            String cidr = destination.get().toString();
            // iproute2 lists a host route without its /32.
            String listed = cidr.endsWith("/32") ? cidr + " " + cidr.substring(0, cidr.length() - 3) : cidr;
            script.append("if covers ").append(cidr).append("; then\n")
                    .append("  echo 'left out the route to ").append(cidr)
                    .append(": it covers an address the instance reaches Floci at' >&2\n")
                    .append("else\n")
                    .append("  keep=\"${keep}").append(listed).append(" \"\n")
                    .append("fi\n");
            replace.append("case \"$keep\" in *\" ").append(cidr).append(" \"*)\n")
                    .append("  case \"$(ip -4 route show exact ").append(cidr).append(")\" in\n")
                    .append("    ''|*'proto ").append(ROUTE_PROTOCOL).append("'*) ")
                    .append(blackhole ? "ip route replace blackhole " + cidr : "ip route replace " + cidr + " " + via)
                    .append(" proto ").append(ROUTE_PROTOCOL)
                    .append(" || { echo 'could not route ").append(cidr).append(" ").append(via)
                    .append("' >&2; status=1; } ;;\n")
                    .append("    *) echo 'kept the route to ").append(cidr)
                    .append(" that is not Floci'\"'\"'s' >&2 ;;\n")
                    .append("  esac ;;\n")
                    .append("esac\n");
        }
        return script
                .append("ip -4 route show proto ").append(ROUTE_PROTOCOL)
                .append(" | while read -r type destination rest; do\n")
                .append("  [ \"$type\" = blackhole ] || { destination=$type; type=; }\n")
                .append("  case \"$keep\" in *\" $destination \"*) ;; *) ip route del $type \"$destination\" proto ")
                .append(ROUTE_PROTOCOL).append(" || echo \"could not delete $destination\" >&2 ;; esac\n")
                .append("done\n")
                .append(replace)
                .append("exit $status\n")
                .toString();
    }
}
