package io.floci.aws.services.emr;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Clock;

/**
 * A cluster's Zeppelin server as a browser or a client outside the cluster reaches it, through Floci, on a host of the
 * cluster's own, {@code <cluster id>.}{@value EmrZeppelin#HOST_LABEL}{@code .<Floci's host and port>}, as EMR's users
 * reach it on the primary node, where "Zeppelin server is found at port 8890": no AWS API gives an address for it. Its
 * notebooks' WebSocket goes through the same host. {@link EmrClusterHostRoutes} routes it once the server answers, and
 * starts it where none has run ({@link EmrService#startZeppelinServer}).
 */
@ApplicationScoped
public class EmrZeppelinRoutes extends EmrClusterHostRoutes {

    @Inject
    public EmrZeppelinRoutes(EmrService clusters) {
        this(clusters, Clock.systemUTC());
    }

    EmrZeppelinRoutes(EmrService clusters, Clock clock) {
        super(EmrZeppelin.HOST_LABEL, EmrZeppelin.APPLICATION,
                clusters::zeppelinCluster, (clusterId, port) -> clusters.zeppelinInterface(clusterId),
                clusters::startZeppelinServer, clock);
    }
}
