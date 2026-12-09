package io.floci.aws.services.emr;

import io.floci.aws.core.common.AppUiRoute;
import io.floci.aws.core.common.AppUiRoutes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Clock;

/**
 * A cluster's Flink history server as a browser outside the cluster reaches it, through Floci, on a host of the
 * cluster's own, {@code <cluster id>.}{@value EmrFlink#HOST_LABEL}{@code .<Floci's host and port>}, as EMR's users
 * reach it on the primary node, "http://master-public-dns-name:8082/": EMR's on-cluster application UIs have no Flink,
 * so no AWS API gives an address for it. {@link EmrClusterHostRoutes} routes it once the primary node is ready, which
 * waits for the server to answer.
 */
@ApplicationScoped
public class EmrFlinkRoutes implements AppUiRoutes {

    private final EmrClusterHostRoutes routes;

    @Inject
    public EmrFlinkRoutes(EmrService clusters) {
        this(clusters, Clock.systemUTC());
    }

    EmrFlinkRoutes(EmrService clusters, Clock clock) {
        this.routes = new EmrClusterHostRoutes(EmrFlink.HOST_LABEL, EmrFlink.APPLICATION, clusters::flinkCluster,
                clusters::webInterface, clusters::startPrimaryNode, clock);
    }

    @Override
    public String hostLabel() {
        return routes.hostLabel();
    }

    @Override
    public String service() {
        return routes.service();
    }

    @Override
    public AppUiRoute route(String hostHeader, String scheme) {
        return routes.route(hostHeader, scheme);
    }
}
