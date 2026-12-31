package io.floci.aws.services.emr;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Clock;

/**
 * A cluster's Trino as clients outside the cluster reach it, through Floci, on a host of the cluster's own,
 * {@code <cluster id>.}{@value EmrTrino#HOST_LABEL}{@code .<Floci's host and port>}, as
 * {@link EmrClusterHostRoutes} routes it. Trino takes a password only where the scheme a client reached it over is
 * HTTPS, through Floci with its TLS on.
 */
@ApplicationScoped
public class EmrTrinoRoutes extends EmrClusterHostRoutes {

    @Inject
    public EmrTrinoRoutes(EmrService clusters) {
        this(clusters, Clock.systemUTC());
    }

    EmrTrinoRoutes(EmrService clusters, Clock clock) {
        super(EmrTrino.ENGINE, clusters, clock);
    }
}
