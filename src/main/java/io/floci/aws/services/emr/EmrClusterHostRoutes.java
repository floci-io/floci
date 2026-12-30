package io.floci.aws.services.emr;

import io.floci.aws.core.common.AppUiRoute;
import io.floci.aws.core.common.AppUiRoutes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * An application of a cluster's primary node as clients outside the cluster reach it, through Floci, on a host of the
 * cluster's own, {@code <cluster id>.<the application's host label>.<Floci's host and port>}, as EMR's clients reach it
 * on the primary node: no AWS API gives an address for it. The host asks for no credentials of its own: the
 * application asks for those the cluster's configuration sets, and where it sets none, whoever reaches Floci's port
 * reaches the application. The request keeps the host it was asked on, and the scheme it was reached over goes on as
 * {@code X-Forwarded-Proto}, as a query engine names a query's next pages by both. A cluster whose application is not
 * reachable yet has it started, for most its primary node, as an application UI link does, and the request answered
 * with a {@code 503}, which a query engine's clients try again on. The routes of each host label are a bean of their
 * own that extends this: a query engine's ({@link #EmrClusterHostRoutes(EmrQueryEngine, EmrService, Clock)},
 * {@link EmrQueryEngine#address}) for {@link EmrTrinoRoutes} and {@link EmrPrestoRoutes}.
 */
class EmrClusterHostRoutes implements AppUiRoutes {

    // No source gives these, as no AWS API serves these applications; they are Floci's: the cluster's id, then the
    // application's name.
    static final String NO_SUCH_CLUSTER = "No EMR cluster %s runs Floci's %s.";
    static final String CLUSTER_ENDED = "EMR cluster %s is no longer running, and its %s is there only while it is"
            + " RUNNING or WAITING.";
    static final String NOT_READY = "The %2$s of EMR cluster %1$s is starting. Try again in a moment.";
    static final String NOT_RUN = "The %2$s of EMR cluster %1$s does not run: %3$s.";
    // How long a port found for a cluster's application is used before it is asked for again, as for the application
    // UIs.
    private static final Duration ENDPOINT_RECHECK = Duration.ofSeconds(10);
    // A cluster's id, as a host name holds it, without case.
    private static final Pattern CLUSTER_ID = Pattern.compile("j-[a-z0-9]+");

    private final String hostLabel;
    private final String application;
    private final Function<String, Optional<HostedCluster>> clusterOf;
    private final BiFunction<String, Integer, Optional<ContainerLifecycleManager.EndpointInfo>> endpointOf;
    private final Consumer<String> start;
    private final Clock clock;
    // Where Floci found each cluster's application, and when, by account and cluster.
    private final Map<String, Found> endpoints = new ConcurrentHashMap<>();

    /**
     * The routes of hosts labelled {@code hostLabel} to {@code application}, as messages name it: on the cluster
     * {@code clusterOf} gives for an id, empty where it runs none, at the address {@code endpointOf} gives for the
     * cluster's id and the application's port, empty until it answers; {@code start} starts the application of a
     * cluster, by its id, as the cluster's account: {@link EmrService#startPrimaryNode} where the primary node runs
     * it.
     */
    EmrClusterHostRoutes(String hostLabel, String application, Function<String, Optional<HostedCluster>> clusterOf,
                         BiFunction<String, Integer, Optional<ContainerLifecycleManager.EndpointInfo>> endpointOf,
                         Consumer<String> start, Clock clock) {
        this.hostLabel = hostLabel;
        this.application = application;
        this.clusterOf = clusterOf;
        this.endpointOf = endpointOf;
        this.start = start;
        this.clock = clock;
    }

    // Quarkus builds the client proxy of an @ApplicationScoped subclass through this; the proxy never uses it.
    protected EmrClusterHostRoutes() {
        this(null, null, null, null, null, null);
    }

    /**
     * The address clients outside the cluster reach the application of the hosts labelled {@code hostLabel} at,
     * through Floci at {@code baseUrl}: a host of the cluster's own under the label, as EMR's clients reach the
     * primary node's.
     */
    static String address(String hostLabel, String baseUrl, String clusterId) {
        URI base = URI.create(baseUrl);
        return base.getScheme() + "://" + clusterId.toLowerCase(Locale.ROOT) + "." + hostLabel + "."
                + base.getRawAuthority();
    }

    /**
     * The routes of {@code engine}'s host: to a cluster that runs it, at the port its {@code <engine>-config} names,
     * over HTTPS where it serves it, once it has answered queries; refused where the engine would not keep out who the
     * cluster's configuration means it to ({@link EmrQueryEngine#refusal}).
     */
    EmrClusterHostRoutes(EmrQueryEngine engine, EmrService clusters, Clock clock) {
        this(engine.hostLabel(), engine.application(),
                clusterId -> clusters.queryEngineCluster(clusterId).filter(found -> found.engine() == engine)
                        .map(found -> new HostedCluster(found.accountId(), found.region(), found.clusterId(),
                                found.state(), found.port(), found.tls(), found.refusal() != null
                                ? String.format(NOT_RUN, found.clusterId(), engine.application(), found.refusal())
                                : null)),
                clusters::queryEngineInterface, clusters::startPrimaryNode, clock);
    }

    /**
     * A cluster that runs a host's application: its account, Region, id and state, the port the application listens
     * on, whether it serves HTTPS there, with the cluster's certificates, which the route takes as they are, as it
     * takes those of the cluster's other interfaces ({@link AppUiRoute#withTls}), and why its host does not reach the
     * application, as the message a request gets, null where it does.
     */
    record HostedCluster(String accountId, String region, String clusterId, String state, int port, boolean tls,
                         String refusal) {

        /** One whose application serves HTTP. */
        HostedCluster(String accountId, String region, String clusterId, String state, int port, String refusal) {
            this(accountId, region, clusterId, state, port, false, refusal);
        }
    }

    private record Found(ContainerLifecycleManager.EndpointInfo endpoint, Instant at) {
    }

    @Override
    public String hostLabel() {
        return hostLabel;
    }

    @Override
    public String service() {
        return "emr";
    }

    /**
     * The route of a request whose {@code Host} is {@code hostHeader}, over {@code scheme}: to the application of the
     * cluster the host names, once it answers; null where the host is not one of this label's.
     */
    @Override
    public AppUiRoute route(String hostHeader, String scheme) {
        String host = hostHeader.toLowerCase(Locale.ROOT);
        int dot = host.indexOf('.');
        if (dot <= 0 || !host.startsWith(hostLabel + ".", dot + 1)
                || !CLUSTER_ID.matcher(host.substring(0, dot)).matches()) {
            return null;
        }
        // A cluster's id is j- and capitals and digits, which the host holds in lower case.
        String clusterId = "j-" + host.substring(2, dot).toUpperCase(Locale.ROOT);
        HostedCluster cluster = clusterOf.apply(clusterId).orElse(null);
        if (cluster == null) {
            return AppUiRoute.refused(404, String.format(NO_SUCH_CLUSTER, clusterId, application));
        }
        if (cluster.refusal() != null) {
            // Failing closed: an application that would not keep out who the cluster means it to is reached by no one.
            return AppUiRoute.refused(403, cluster.refusal());
        }
        String key = cluster.accountId() + "/" + cluster.clusterId();
        if (!EmrClusterLifecycle.RUNNING.equals(cluster.state())
                && !EmrClusterLifecycle.WAITING.equals(cluster.state())) {
            endpoints.remove(key);
            return EmrClusterLifecycle.isTerminated(cluster.state())
                    || EmrClusterLifecycle.TERMINATING.equals(cluster.state())
                    ? AppUiRoute.refused(404, String.format(CLUSTER_ENDED, cluster.clusterId(), application))
                    : AppUiRoute.refused(503, String.format(NOT_READY, cluster.clusterId(), application));
        }
        Instant now = clock.instant();
        Found found = endpoints.get(key);
        if (found == null || !now.isBefore(found.at().plus(ENDPOINT_RECHECK))) {
            ContainerLifecycleManager.EndpointInfo endpoint = RequestScopes.callAs(cluster.accountId(),
                    cluster.region(), () -> endpointOf.apply(cluster.clusterId(), cluster.port()))
                    .orElse(null);
            if (endpoint == null) {
                endpoints.remove(key);
                RequestScopes.runAs(cluster.accountId(), cluster.region(), () -> start.accept(cluster.clusterId()));
                return AppUiRoute.refused(503, String.format(NOT_READY, cluster.clusterId(), application));
            }
            found = new Found(endpoint, now);
            endpoints.put(key, found);
        }
        Found routed = found;
        AppUiRoute route = new AppUiRoute(found.endpoint().host(), found.endpoint().port(), Map.of(),
                () -> endpoints.remove(key, routed), 0, null, 503,
                String.format(NOT_READY, cluster.clusterId(), application))
                .withHeaders(Map.of("X-Forwarded-Proto", scheme));
        return cluster.tls() ? route.withTls() : route;
    }
}
