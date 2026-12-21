package io.floci.aws.services.aps;

import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SignedServiceRoute;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.ext.Provider;

/**
 * Rewrites a workspace's Prometheus-compatible API paths onto an internal prefix before JAX-RS
 * route matching. Registered directly, {@code /workspaces/{id}/api/v1/...} would compete with S3's
 * {@code /{bucket}/{key}} routes, so a path-style request for a bucket named {@code workspaces}
 * would reach the data plane. Only a request signed for {@code aps} whose path is one the vendored
 * API table serves, or PreviewAnomalyDetector's, which Floci answers itself
 * ({@link ApsAnomalyDetectorPreviewController}), is rewritten; anything else keeps its path. The
 * preview's path has the shape of DescribeAnomalyDetector's on the control plane, which AMP serves
 * on another host, and a detector's ID starts with {@code ad-}, so the two never meet.
 */
@Provider
@PreMatching
public class ApsDataPlaneRouteFilter implements ContainerRequestFilter {

    static final String INTERNAL_PREFIX = "/_aps";

    private final SignedServiceRoute route;

    @Inject
    public ApsDataPlaneRouteFilter(ResolvedServiceCatalog catalog) {
        ApsPrometheusApis apis = ApsPrometheusApis.table();
        this.route = new SignedServiceRoute(catalog, "aps", INTERNAL_PREFIX,
                path -> apis.servesPath(path) || ApsAnomalyDetectorPreviewController.PATH.matcher(path).matches());
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        route.apply(ctx);
    }
}
