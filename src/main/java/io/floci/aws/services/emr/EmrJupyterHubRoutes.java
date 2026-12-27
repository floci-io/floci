package io.floci.aws.services.emr;

import io.floci.aws.core.common.AppUiRoute;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Clock;

/**
 * A cluster's JupyterHub as a browser or a client outside the cluster reaches it, through Floci, on a host of the
 * cluster's own, {@code <cluster id>.}{@value EmrJupyterHub#HOST_LABEL}{@code .<Floci's host and port>}, as EMR's users
 * reach it on the primary node, "https://MasterNodeDNS:9443": EMR's on-cluster application UIs have no JupyterHub, so
 * no AWS API gives an address for it. {@link EmrClusterHostRoutes} routes it while JupyterHub's container runs, and
 * starts the primary node, which starts JupyterHub, where none runs; Floci reaches it over HTTPS, as it serves, with
 * the self-signed certificate its container makes ({@link EmrJupyterHub#ENTRYPOINT}).
 */
@ApplicationScoped
public class EmrJupyterHubRoutes extends EmrClusterHostRoutes {

    @Inject
    public EmrJupyterHubRoutes(EmrService clusters) {
        this(clusters, Clock.systemUTC());
    }

    EmrJupyterHubRoutes(EmrService clusters, Clock clock) {
        super(EmrJupyterHub.HOST_LABEL, EmrJupyterHub.APPLICATION, clusters::jupyterHubCluster,
                clusters::jupyterHubInterface, clusters::startPrimaryNode, clock);
    }

    @Override
    public AppUiRoute route(String hostHeader, String scheme) {
        AppUiRoute route = super.route(hostHeader, scheme);
        return route == null || route.refusal() != null ? route : route.withTls();
    }
}
