package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerPort;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.function.IntFunction;

/**
 * Allocates host ports from a configured range for callers that must know the port before
 * the container starts, or that hand it out themselves (ECR, EC2, MSK and other range-based
 * managers). A binding that only needs some free port uses a dynamic port instead
 * ({@code ContainerBuilder.Builder#withDynamicPort}), which leaves the choice to the daemon.
 *
 * <p>Shared code: floci-core has this class too. Replace this copy once {@code floci-core.version} includes it, see
 * <a href="https://github.com/floci-io/floci/issues/12918">#12918</a>.
 */
@ApplicationScoped
public class PortAllocator {

    private static final Logger LOG = Logger.getLogger(PortAllocator.class);
    private static final int SHORT_ID_LENGTH = 12;

    // Ports reserved by this process but not yet bound by Docker.
    // Prevents TOCTOU races when multiple containers are launched concurrently.
    private final Set<Integer> reserved = new ConcurrentSkipListSet<>();

    // Nullable: the no-arg constructor below (used throughout this class's own
    // test suite, and by any caller that predates this field) leaves it null,
    // which keeps isPortBoundByAnyContainer a no-op and this class's behavior
    // toward every existing caller byte-identical. Only the CDI-managed
    // instance - built via the @Inject constructor - ever has one.
    private final DockerClient dockerClient;
    // Nullable for the same reason: without it, allocateForInProcessListener is allocate.
    private final CurrentContainerNetworkResolver currentContainer;

    public PortAllocator() {
        this(null, null);
    }

    public PortAllocator(DockerClient dockerClient) {
        this(dockerClient, null);
    }

    @Inject
    public PortAllocator(DockerClient dockerClient, CurrentContainerNetworkResolver currentContainer) {
        this.dockerClient = dockerClient;
        this.currentContainer = currentContainer;
    }

    /**
     * Atomically finds and reserves a free TCP port within the specified range.
     * The port is held in-memory until {@link #release(int)} is called, preventing
     * concurrent callers from picking the same port before Docker binds it.
     *
     * @param basePort the lowest port number to try (inclusive)
     * @param maxPort  the highest port number to try (inclusive)
     * @return a reserved free port within the range
     * @throws RuntimeException if no free port is available in the range
     */
    public synchronized int allocate(int basePort, int maxPort) {
        // One Docker API round-trip per allocation, not one per candidate: the
        // snapshot is only as fresh as the moment allocate() started either way,
        // and this loop runs inside a lock every consumer of the shared
        // allocator blocks on.
        return allocateFrom(basePort, maxPort, publishedHostPorts(null));
    }

    /**
     * Allocates a port for a listener Floci binds in its own process, such as an MWAA environment's
     * web proxy. Inside a container, a host port Docker publishes for Floci's own container is that
     * listener's way in, not a port someone else holds, so publishing the range on Floci's container
     * must not use it up; a port another container publishes still is, since the host would route it
     * there. Floci's container is the one its hostname names, which Docker sets to the container's
     * short id unless told otherwise; one it cannot find there has its ports counted as taken.
     * Outside a container this is {@link #allocate}, since a port Docker publishes there is held in
     * the same namespace the listener binds in.
     */
    public synchronized int allocateForInProcessListener(int basePort, int maxPort) {
        return allocateFrom(basePort, maxPort, publishedHostPorts(ownContainer()));
    }

    /**
     * Allocates {@code port} itself for a listener Floci binds in its own process, as {@link #allocateIfFree} does,
     * counting the ports Floci's own container publishes as free, as {@link #allocateForInProcessListener} does: a
     * listener that kept its port across a restart finds it again inside a container that publishes the range.
     */
    public synchronized OptionalInt allocateIfFreeForInProcessListener(int port) {
        if (!available(port, publishedHostPorts(ownContainer()))) {
            return OptionalInt.empty();
        }
        reserved.add(port);
        LOG.debugv("Allocated port {0}", String.valueOf(port));
        return OptionalInt.of(port);
    }

    /** Floci's own container, as its hostname names it, or null outside a container or when it can't be told. */
    private String ownContainer() {
        return currentContainer != null ? currentContainer.resolveContainerId().orElse(null) : null;
    }

    private int allocateFrom(int basePort, int maxPort, Set<Integer> published) {
        for (int port = basePort; port <= maxPort; port++) {
            if (available(port, published)) {
                reserved.add(port);
                LOG.debugv("Allocated port {0} from range {1}-{2}", String.valueOf(port), String.valueOf(basePort), String.valueOf(maxPort));
                return port;
            }
        }
        throw new RuntimeException("No free port available in range " + basePort + "-" + maxPort);
    }

    /**
     * Allocates {@code port} itself when {@link #allocate} would hand it out, or answers empty when it is reserved,
     * published by a container or bound. A failure reading Docker's published ports propagates rather than reading
     * as a taken port.
     */
    public synchronized OptionalInt allocateIfFree(int port) {
        if (!available(port, publishedHostPorts(null))) {
            return OptionalInt.empty();
        }
        reserved.add(port);
        LOG.debugv("Allocated port {0}", String.valueOf(port));
        return OptionalInt.of(port);
    }

    /**
     * Keeps {@code port}, which the caller already holds, when no container publishes it and nothing binds it, and
     * answers empty, releasing it, otherwise. The reservation stays in place while the port is checked, so no other
     * caller can take it meanwhile, as one could between a {@link #release} and an {@link #allocateIfFree}.
     */
    public synchronized OptionalInt keepIfFree(int port) {
        if (!publishedHostPorts(null).contains(port) && isPortFree(port)) {
            reserved.add(port);
            return OptionalInt.of(port);
        }
        reserved.remove(port);
        return OptionalInt.empty();
    }

    private boolean available(int port, Set<Integer> published) {
        return !reserved.contains(port) && !published.contains(port) && isPortFree(port);
    }

    /**
     * Marks a port as reserved without probing whether it is free. Used on restart to
     * re-reserve host ports already held by surviving containers (e.g. persisted EC2
     * port forwards) so the allocator does not hand them out again.
     */
    public synchronized void markReserved(int port) {
        reserved.add(port);
    }

    /**
     * Releases a previously allocated port back to the pool.
     * Should be called when the Docker container that was using the port is removed.
     */
    public void release(int port) {
        if (reserved.remove(port)) {
            LOG.debugv("Released port {0}", String.valueOf(port));
        }
    }

    /**
     * Allocates a port in the range and hands it to {@code start}, moving on to the next port while
     * Docker refuses the chosen one as already in use. {@link #allocate} cannot rule that out: its
     * probe races Docker binding the port, and from inside a container it cannot see a host process
     * holding one. Refused ports stay reserved until this returns, so no port is tried twice, and are
     * then released, so each is usable again once its holder goes away. Once {@code start} returns,
     * the port is the caller's to release; any other failure releases it and propagates.
     */
    public <T> T allocateAndStart(int basePort, int maxPort, IntFunction<T> start) {
        List<Integer> refused = new ArrayList<>();
        try {
            while (true) {
                int port;
                try {
                    port = allocate(basePort, maxPort);
                } catch (RuntimeException e) {
                    if (refused.isEmpty()) {
                        throw e;
                    }
                    throw new RuntimeException("Docker reports host ports " + refused
                            + " already in use and no other port in " + basePort + "-" + maxPort + " is free", e);
                }
                try {
                    return start.apply(port);
                } catch (RuntimeException e) {
                    if (!isHostPortCollision(e)) {
                        release(port);
                        throw e;
                    }
                    refused.add(port);
                    LOG.warnv("Docker reports host port {0} in use; trying another port in {1}-{2}",
                            String.valueOf(port), String.valueOf(basePort), String.valueOf(maxPort));
                }
            }
        } finally {
            refused.forEach(this::release);
        }
    }

    private static boolean isHostPortCollision(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            String message = cause.getMessage();
            if (message != null && (message.toLowerCase(Locale.ROOT).contains("port is already allocated")
                    || message.toLowerCase(Locale.ROOT).contains("address already in use"))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks if a specific port is currently free.
     *
     * <p>This binds a {@link ServerSocket} in floci's OWN network namespace. That
     * namespace is meaningful when floci itself runs as a bare process, but floci
     * normally runs inside its own Docker container, where every other network
     * namespace on the host - in particular a SIBLING container's own {@code -p
     * hostPort:containerPort} publication (an EKS cluster's k3s container, an
     * MSK broker, an ECR registry mirror) - is completely invisible to this
     * check: "is port free" here can only ever mean "free inside my own
     * container," which is not the question a caller allocating a HOST port for
     * a sibling container is actually asking. See {@link #publishedHostPorts}
     * for the other half {@link #allocate} needs to answer that question for real.
     *
     * @param port the port to check
     * @return true if the port is available, false otherwise
     */
    public boolean isPortFree(int port) {
        try (ServerSocket socket = new ServerSocket(port)) {
            socket.setReuseAddress(true);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Snapshots every host port ANY Docker container currently publishes
     * (running or not - a container mid-{@code docker run} that has not
     * started yet, the shape a losing race between two sibling k3s containers
     * takes, still holds its port binding). This is what {@link #isPortFree}
     * cannot see from inside floci's own container network namespace, and why
     * {@link #allocate} checks both: a host running two floci instances that
     * each manage their own sibling containers on the SAME Docker host - two
     * independently-started EKS real-mode clusters both allocating host port
     * 6500 for their own k3s API server container, because each floci
     * instance's own in-process/in-namespace check saw its OWN container as
     * having nothing bound - is exactly the case this closes. One Docker API
     * call per invocation; {@link #allocate} calls it once per allocation and
     * checks every candidate against the returned snapshot.
     *
     * <p>Returns an empty set (never blocks allocation) when this instance was
     * built without a {@link DockerClient} - the no-arg constructor's own
     * contract, unchanged for every caller that predates this method - or when
     * the Docker API call itself fails, matching {@link #isPortFree}'s own
     * fail-permissive posture for a probe that could not be completed.
     *
     * <p>{@code ownContainer}, when not null, is Floci's own container's id or name, whose ports are
     * left out.
     */
    Set<Integer> publishedHostPorts(String ownContainer) {
        if (dockerClient == null) {
            return Set.of();
        }
        try {
            List<Container> containers = dockerClient.listContainersCmd().withShowAll(true).exec();
            Set<Integer> published = new HashSet<>();
            for (Container c : containers) {
                if (ownContainer != null && isContainer(c, ownContainer)) {
                    continue;
                }
                ContainerPort[] ports = c.getPorts();
                if (ports == null) {
                    continue;
                }
                for (ContainerPort p : ports) {
                    Integer publicPort = p.getPublicPort();
                    if (publicPort != null) {
                        published.add(publicPort);
                    }
                }
            }
            return published;
        } catch (Exception e) {
            LOG.debugv("Error checking Docker port bindings: {0}", e.getMessage());
            return Set.of();
        }
    }

    // A container's id starts with the short id Docker gives it as its hostname, twelve characters; a name is listed
    // with a leading slash.
    private static boolean isContainer(Container container, String idOrName) {
        String id = container.getId();
        if (id != null && idOrName.length() >= SHORT_ID_LENGTH && id.startsWith(idOrName)) {
            return true;
        }
        String[] names = container.getNames();
        return names != null && Arrays.asList(names).contains("/" + idOrName);
    }
}
