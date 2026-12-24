package io.floci.aws.services.emr;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Clock;

/**
 * A cluster's PrestoDB as clients outside the cluster reach it, through Floci, on a host of the cluster's own,
 * {@code <cluster id>.}{@value EmrPresto#HOST_LABEL}{@code .<Floci's host and port>}, as {@link EmrClusterHostRoutes}
 * routes it. PrestoDB takes no password over it, as it takes one only over its own HTTPS ({@link EmrPresto}).
 */
@ApplicationScoped
public class EmrPrestoRoutes extends EmrClusterHostRoutes {

    @Inject
    public EmrPrestoRoutes(EmrService clusters) {
        this(clusters, Clock.systemUTC());
    }

    EmrPrestoRoutes(EmrService clusters, Clock clock) {
        super(EmrPresto.ENGINE, clusters, clock);
    }
}
