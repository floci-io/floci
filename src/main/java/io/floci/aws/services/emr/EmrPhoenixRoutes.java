package io.floci.aws.services.emr;

import io.floci.aws.core.common.AppUiRoute;
import io.floci.aws.core.common.AppUiRoutes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Clock;

/**
 * A cluster's Phoenix Query Server as a client outside the cluster reaches it, through Floci, on a host of the
 * cluster's own, {@code <cluster id>.}{@value EmrPhoenix#HOST_LABEL}{@code .<Floci's host and port>}, as EMR's
 * clients reach it on the primary node, Phoenix's "thin" client "at a default port 8765": no AWS API gives an address
 * for it. A thin JDBC client names the host in its URL, {@code jdbc:phoenix:thin:url=http://<host>;serialization=
 * PROTOBUF}. {@link EmrClusterHostRoutes} routes it once the primary node is ready, which waits for the Query Server
 * to take connections ({@link EmrPhoenix#queryServerReady}).
 */
@ApplicationScoped
public class EmrPhoenixRoutes implements AppUiRoutes {

    private final EmrClusterHostRoutes routes;

    @Inject
    public EmrPhoenixRoutes(EmrService clusters) {
        this(clusters, Clock.systemUTC());
    }

    EmrPhoenixRoutes(EmrService clusters, Clock clock) {
        this.routes = new EmrClusterHostRoutes(EmrPhoenix.HOST_LABEL, EmrPhoenix.APPLICATION,
                clusters::phoenixCluster, clusters::webInterface, clusters::startPrimaryNode, clock);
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
