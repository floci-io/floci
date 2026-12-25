package io.floci.aws.services.emr;

import io.floci.aws.core.common.AppUiRoute;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Clock;

/**
 * A cluster's Hue as a browser or a client outside the cluster reaches it, through Floci, on a host of the cluster's
 * own, {@code <cluster id>.}{@value EmrHue#HOST_LABEL}{@code .<Floci's host and port>}, as EMR's users reach it on the
 * primary node, "http://master public DNS:8888": EMR's on-cluster application UIs have no Hue, so no AWS API gives an
 * address for it. {@link EmrClusterHostRoutes} routes it while Hue's container runs, and starts the primary node,
 * which starts Hue, where none runs; a request waits on Hue as long as Hue itself does
 * ({@link EmrHue#REQUEST_TIMEOUT}).
 */
@ApplicationScoped
public class EmrHueRoutes extends EmrClusterHostRoutes {

    @Inject
    public EmrHueRoutes(EmrService clusters) {
        this(clusters, Clock.systemUTC());
    }

    EmrHueRoutes(EmrService clusters, Clock clock) {
        super(EmrHue.HOST_LABEL, EmrHue.APPLICATION, clusters::hueCluster, clusters::hueInterface,
                clusters::startPrimaryNode, clock);
    }

    @Override
    public AppUiRoute route(String hostHeader, String scheme) {
        AppUiRoute route = super.route(hostHeader, scheme);
        return route == null ? null : route.withIdleTimeout(EmrHue.REQUEST_TIMEOUT);
    }
}
