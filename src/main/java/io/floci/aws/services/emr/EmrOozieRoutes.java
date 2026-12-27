package io.floci.aws.services.emr;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Clock;

/**
 * A cluster's Oozie server as a client outside the cluster reaches it, through Floci, on a host of the cluster's own,
 * {@code <cluster id>.}{@value EmrOozie#HOST_LABEL}{@code .<Floci's host and port>}, as EMR's users reach it on the
 * primary node, at the port {@code oozie-default.xml} gives {@code oozie.http.port}, 11000: no AWS API gives an address
 * for it. It serves Oozie's web services API, which the {@code oozie} command's {@code -oozie} URL and Hue's Oozie
 * application call; "The Oozie native web interface is not supported on Amazon EMR" (Release Guide, "Apache Oozie"),
 * and Floci's Oozie has none either. {@link EmrClusterHostRoutes} routes it once the server answers, and starts it
 * where none has run ({@link EmrService#startOozieServer}).
 */
@ApplicationScoped
public class EmrOozieRoutes extends EmrClusterHostRoutes {

    @Inject
    public EmrOozieRoutes(EmrService clusters) {
        this(clusters, Clock.systemUTC());
    }

    EmrOozieRoutes(EmrService clusters, Clock clock) {
        super(EmrOozie.HOST_LABEL, EmrOozie.APPLICATION,
                clusters::oozieCluster, (clusterId, port) -> clusters.oozieInterface(clusterId),
                clusters::startOozieServer, clock);
    }
}
