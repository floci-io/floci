package io.floci.aws.services.emr;

import io.floci.aws.core.common.AppUiRoute;
import io.floci.aws.core.common.AppUiRoutes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * A cluster's query engine as clients outside the cluster reach it, through Floci, on a host of the cluster's own,
 * {@code <cluster id>.<the engine's host label>.<Floci's host and port>} ({@link EmrQueryEngine#address}), as EMR's
 * clients reach the engine on the primary node: no AWS API gives an address for it. The host asks for no credentials
 * of its own: the cluster's engine asks for those its {@code <engine>-config} and
 * {@code <engine>-password-authenticator} configure, and where they configure none, whoever reaches Floci's port
 * reaches the cluster's engine. The engine names a query's next pages by the host it was asked on, which the request
 * keeps, and by the scheme it was reached over, which goes on as {@code X-Forwarded-Proto}. A cluster whose engine is
 * not running yet has its primary node started, as an application UI link does, and the request answered with a
 * {@code 503}, which the engine's clients try again on. One of these serves each engine, for the bean of its routes
 * ({@link EmrTrinoRoutes}).
 */
final class EmrQueryEngineRoutes implements AppUiRoutes {

    // No source gives these, as no AWS API serves the engines; they are Floci's: the cluster's id, then the engine's
    // name.
    static final String NO_SUCH_CLUSTER = "No EMR cluster %s runs Floci's %s.";
    static final String CLUSTER_ENDED = "EMR cluster %s is no longer running, and its %s is there only while it is"
            + " RUNNING or WAITING.";
    static final String NOT_READY = "The %2$s of EMR cluster %1$s is starting. Try again in a moment.";
    static final String NOT_RUN = "The %2$s of EMR cluster %1$s does not run: %3$s.";
    // How long a port found for a cluster's engine is used before it is asked for again, as for the application UIs.
    private static final Duration ENDPOINT_RECHECK = Duration.ofSeconds(10);
    // A cluster's id, as a host name holds it, without case.
    private static final Pattern CLUSTER_ID = Pattern.compile("j-[a-z0-9]+");

    private final EmrQueryEngine engine;
    private final EmrService clusters;
    private final Clock clock;
    // Where Floci found each cluster's engine, and when, by account and cluster.
    private final Map<String, Found> endpoints = new ConcurrentHashMap<>();

    EmrQueryEngineRoutes(EmrQueryEngine engine, EmrService clusters, Clock clock) {
        this.engine = engine;
        this.clusters = clusters;
        this.clock = clock;
    }

    private record Found(ContainerLifecycleManager.EndpointInfo endpoint, Instant at) {
    }

    @Override
    public String hostLabel() {
        return engine.hostLabel();
    }

    @Override
    public String service() {
        return "emr";
    }

    /**
     * The route of a request whose {@code Host} is {@code hostHeader}, over {@code scheme}: to the engine of the
     * cluster the host names, once it answers queries; null where the host is not one of a cluster's engine.
     */
    @Override
    public AppUiRoute route(String hostHeader, String scheme) {
        String host = hostHeader.toLowerCase(Locale.ROOT);
        int dot = host.indexOf('.');
        if (dot <= 0 || !host.startsWith(engine.hostLabel() + ".", dot + 1)
                || !CLUSTER_ID.matcher(host.substring(0, dot)).matches()) {
            return null;
        }
        // A cluster's id is j- and capitals and digits, which the host holds in lower case.
        String clusterId = "j-" + host.substring(2, dot).toUpperCase(Locale.ROOT);
        EmrService.QueryEngineCluster cluster = clusters.queryEngineCluster(clusterId)
                .filter(found -> found.engine() == engine).orElse(null);
        String name = engine.application();
        if (cluster == null) {
            return AppUiRoute.refused(404, String.format(NO_SUCH_CLUSTER, clusterId, name));
        }
        if (cluster.refusal() != null) {
            // Failing closed: an engine that would not keep out who the cluster means it to is reached by no one.
            return AppUiRoute.refused(403, String.format(NOT_RUN, cluster.clusterId(), name, cluster.refusal()));
        }
        String key = cluster.accountId() + "/" + cluster.clusterId();
        if (!EmrClusterLifecycle.RUNNING.equals(cluster.state())
                && !EmrClusterLifecycle.WAITING.equals(cluster.state())) {
            endpoints.remove(key);
            return EmrClusterLifecycle.isTerminated(cluster.state())
                    || EmrClusterLifecycle.TERMINATING.equals(cluster.state())
                    ? AppUiRoute.refused(404, String.format(CLUSTER_ENDED, cluster.clusterId(), name))
                    : AppUiRoute.refused(503, String.format(NOT_READY, cluster.clusterId(), name));
        }
        Instant now = clock.instant();
        Found found = endpoints.get(key);
        if (found == null || !now.isBefore(found.at().plus(ENDPOINT_RECHECK))) {
            ContainerLifecycleManager.EndpointInfo endpoint = RequestScopes.callAs(cluster.accountId(),
                    cluster.region(), () -> clusters.queryEngineInterface(cluster.clusterId(), cluster.port()))
                    .orElse(null);
            if (endpoint == null) {
                endpoints.remove(key);
                RequestScopes.runAs(cluster.accountId(), cluster.region(),
                        () -> clusters.startPrimaryNode(cluster.clusterId()));
                return AppUiRoute.refused(503, String.format(NOT_READY, cluster.clusterId(), name));
            }
            found = new Found(endpoint, now);
            endpoints.put(key, found);
        }
        Found routed = found;
        return new AppUiRoute(found.endpoint().host(), found.endpoint().port(), Map.of(),
                () -> endpoints.remove(key, routed), 0, null, 503, String.format(NOT_READY, cluster.clusterId(), name))
                .withHeaders(Map.of("X-Forwarded-Proto", scheme));
    }
}
