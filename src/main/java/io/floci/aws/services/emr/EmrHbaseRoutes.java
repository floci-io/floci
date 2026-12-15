package io.floci.aws.services.emr;

import io.floci.aws.core.common.AppUiRoute;
import io.floci.aws.core.common.AppUiRoutes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Clock;

/**
 * The web interface of a cluster's HBase master as a browser outside the cluster reaches it, through Floci, on a host
 * of the cluster's own, {@code <cluster id>.}{@value EmrHbase#HOST_LABEL}{@code .<Floci's host and port>}, as EMR's
 * users reach it on the primary node, "http://master-public-dns-name:16010/": EMR's on-cluster application UIs have
 * no HBase, so no AWS API gives an address for it. {@link EmrClusterHostRoutes} routes it once the primary node is
 * ready, which waits for the master to finish initializing ({@link EmrHbase#masterReady}).
 */
@ApplicationScoped
public class EmrHbaseRoutes implements AppUiRoutes {

    private final EmrClusterHostRoutes routes;

    @Inject
    public EmrHbaseRoutes(EmrService clusters) {
        this(clusters, Clock.systemUTC());
    }

    EmrHbaseRoutes(EmrService clusters, Clock clock) {
        this.routes = new EmrClusterHostRoutes(EmrHbase.HOST_LABEL, EmrHbase.APPLICATION, clusters::hbaseCluster,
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
