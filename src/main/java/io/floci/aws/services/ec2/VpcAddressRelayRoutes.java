package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.services.ec2.net.VpcRoutes;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Gives each relay of {@link VpcAddressRelays} the routes of its subnet's route table, as {@link Ec2InstanceRoutes}
 * gives an EC2 instance ({@link Ec2InstanceRoutes#subnetRoutes}), programmed in the relay's network namespace by
 * {@link SecurityGroupFirewallManager#runInNamespace}. Its replies to a client in a peered VPC, or in one behind a
 * transit gateway, then go back through that connection's router, as the client's packets came; without, they take
 * the relay's default route to the Docker host, which drops traffic between VPC networks.
 *
 * <p>Each program reconciles, as an instance's does: it reads the relay's routes as they are when it runs and brings
 * the namespace to them. A relay is programmed once it is served, and every relay of a VPC when a route or an
 * association of the VPC changes, or a router its routes go through does. A relay whose subnet has no route to
 * program, and whose namespace holds none of Floci's, is left alone, so nothing runs for it.
 */
public final class VpcAddressRelayRoutes {

    private static final Logger LOG = Logger.getLogger(VpcAddressRelayRoutes.class);

    private static final int TIMEOUT_SECONDS = 30;
    private static final String DOCKER_HOST_NAME = "host.docker.internal";

    /** Runs a script in a container's network namespace, as {@link SecurityGroupFirewallManager#runInNamespace}. */
    @FunctionalInterface
    public interface NamespaceRunner {
        ContainerExec.Result run(String containerId, String script, int timeoutSeconds);
    }

    /**
     * A served relay to program: its container, where it is, and the host it reaches its target at, which no route
     * may cover.
     */
    public record Target(String containerId, String accountId, String region, String vpcId, String subnetId,
                         String flociHost, String name) {
    }

    private final Ec2Service ec2;
    private final NamespaceRunner runner;
    private final BooleanSupplier enabled;
    /**
     * Where {@code host.docker.internal} points from a relay on native Linux: the host's address on Docker's default
     * bridge, {@code host-gateway}, which the relay's hosts file maps the name to; empty where Docker resolves the
     * name itself, as Docker Desktop does: null then.
     */
    private final Supplier<String> hostGateway;
    /** Relays a program is queued for; a change that finds one queued leaves it to that program. */
    private final Set<String> queued = ConcurrentHashMap.newKeySet();
    /** The container of each relay whose namespace may hold Floci's routes: one a program set routes in. */
    private final Map<String, String> programmed = new ConcurrentHashMap<>();
    /** Started by the first program, so a Floci that never serves a relay starts no thread. */
    private ExecutorService updates;
    private boolean closed;

    /**
     * @param ec2         reads the route tables and the routes' targets
     * @param runner      runs the routes' script in a relay's namespace
     * @param enabled     whether VPC routes are programmed, as for EC2 instances
     * @param hostGateway where {@code host.docker.internal} points from a relay, or null when Docker resolves it
     */
    public VpcAddressRelayRoutes(Ec2Service ec2, NamespaceRunner runner, BooleanSupplier enabled,
                                 Supplier<String> hostGateway) {
        this.ec2 = ec2;
        this.runner = runner;
        this.enabled = enabled;
        this.hostGateway = hostGateway;
    }

    /**
     * The routes of a service's relays, programmed through {@code firewallManager} while EC2 programs VPC routes
     * ({@code vpc-route-programming}, outside mock mode), as for its instances.
     */
    public static VpcAddressRelayRoutes of(EmulatorConfig config, Ec2Service ec2,
                                           SecurityGroupFirewallManager firewallManager,
                                           DockerBridgeAddress dockerBridgeAddress) {
        return new VpcAddressRelayRoutes(ec2, firewallManager::runInNamespace,
                () -> config.services().ec2().vpcRouteProgramming() && !config.services().ec2().mock(),
                () -> dockerBridgeAddress.resolve().orElse(null));
    }

    /** Routes for relays that get none, as with VPC route programming off. */
    public static VpcAddressRelayRoutes none() {
        return new VpcAddressRelayRoutes(null, (containerId, script, timeout) -> {
            throw new IllegalStateException("no relay routes are programmed");
        }, () -> false, () -> null);
    }

    /**
     * Queues a program of the relay {@code id}, as {@code current} gives it when the program runs: null once it is
     * no longer served.
     */
    public void queue(String id, Supplier<Target> current) {
        if (!enabled.getAsBoolean() || !queued.add(id)) {
            return;
        }
        try {
            updates().execute(() -> {
                queued.remove(id);
                Target target = current.get();
                if (target != null) {
                    program(id, target);
                }
            });
        } catch (RejectedExecutionException e) {
            queued.remove(id);
            LOG.warnv("Could not update the routes of relay {0}: {1}", id, e.getMessage());
        }
    }

    /** Forgets the routes of the relay {@code id}, whose container is gone. */
    public void forget(String id) {
        programmed.remove(id);
    }

    /**
     * Notes that the namespace of the relay {@code id}, in {@code containerId}, may hold Floci's routes from before
     * Floci restarted, so its next program brings it to its routes even with none due.
     */
    public void mayHoldRoutes(String id, String containerId) {
        programmed.put(id, containerId);
    }

    /** Stops the program thread, as Floci shuts down; no program runs after. */
    public synchronized void close() {
        closed = true;
        if (updates != null) {
            updates.shutdownNow();
        }
    }

    /** Waits until the programs queued so far have run; for tests. */
    void awaitUpdates() throws Exception {
        updates().submit(() -> { }).get(60, TimeUnit.SECONDS);
    }

    private synchronized ExecutorService updates() {
        if (closed) {
            throw new RejectedExecutionException("VPC address relay route updates are stopped");
        }
        if (updates == null) {
            updates = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "vpc-address-relay-routes");
                thread.setDaemon(true);
                return thread;
            });
        }
        return updates;
    }

    /** The routes of the relay's subnet's table that it can be given ({@link Ec2InstanceRoutes#subnetRoutes}). */
    List<VpcRoutes.Entry> routesOf(Target target) {
        if (target.vpcId() == null || target.subnetId() == null) {
            return List.of();
        }
        return Ec2InstanceRoutes.subnetRoutes(ec2, target.name(), target.accountId(), target.region(),
                target.vpcId(), target.subnetId());
    }

    /**
     * {@link VpcRoutes#script} for {@code routes}, guarding {@code flociHost}, the host the relay reaches its target
     * at. The script runs in a helper sharing the relay's namespace but not its hosts file, so for
     * {@code host.docker.internal} it guards {@code hostGateway}, the address the relay's hosts file maps the name to
     * on native Linux (null where there is none), and the name itself where it resolves, as Docker Desktop resolves it.
     */
    static String script(List<VpcRoutes.Entry> routes, String flociHost, String hostGateway) {
        if (!DOCKER_HOST_NAME.equalsIgnoreCase(flociHost)) {
            return VpcRoutes.script(routes, List.of(flociHost == null ? "" : flociHost));
        }
        return VpcRoutes.script(routes, hostGateway == null ? List.of() : List.of(hostGateway), List.of(flociHost));
    }

    private void program(String id, Target target) {
        List<VpcRoutes.Entry> routes;
        try {
            routes = RequestScopes.callAs(target.accountId(), target.region(), () -> routesOf(target));
        } catch (RuntimeException e) {
            LOG.warnv("Could not read the routes of {0}: {1}", target.name(), e.getMessage());
            return;
        }
        if (routes.isEmpty() && !target.containerId().equals(programmed.get(id))) {
            return;
        }
        if (!routes.isEmpty()) {
            // From here the namespace may hold some of them, even should the script fail part way.
            programmed.put(id, target.containerId());
        }
        ContainerExec.Result result;
        try {
            result = runner.run(target.containerId(), script(routes, target.flociHost(), hostGateway.get()),
                    TIMEOUT_SECONDS);
        } catch (RuntimeException e) {
            LOG.warnv("Could not program the routes of {0}: {1}", target.name(), e.getMessage());
            return;
        }
        if (result.exitCode() != 0 || result.timedOut()) {
            LOG.warnv("Could not program the routes of {0}: {1}", target.name(),
                    result.timedOut() ? "timed out" : result.summary());
            return;
        }
        if (routes.isEmpty()) {
            programmed.remove(id);
        }
        String output = VpcRoutes.unsetReports(result.stdout() + "\n" + result.stderr());
        if (!output.isEmpty()) {
            LOG.infov("Programming the routes of {0}: {1}", target.name(), output);
        }
        LOG.debugv("Programmed {0} VPC route(s) for {1}", routes.size(), target.name());
    }
}
