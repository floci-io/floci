package io.floci.aws.services.emr;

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
public class EmrFlinkRoutes extends EmrClusterHostRoutes {

    @Inject
    public EmrFlinkRoutes(EmrService clusters) {
        this(clusters, Clock.systemUTC());
    }

    EmrFlinkRoutes(EmrService clusters, Clock clock) {
        super(EmrFlink.HOST_LABEL, EmrFlink.APPLICATION, clusters::flinkCluster,
                clusters::webInterface, clusters::startPrimaryNode, clock);
    }
}
