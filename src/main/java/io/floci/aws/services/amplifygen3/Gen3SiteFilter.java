package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.RequestHost;
import io.floci.aws.services.amplify.AmplifySiteFilter;
import io.floci.aws.services.amplifygen3.Gen3Site.Hosted;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.annotation.Priority;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.ext.Provider;

import java.time.Instant;
import java.util.Optional;

/**
 * Routes a visitor of a Gen 3 site, by the {@code Host} of the request, to {@link Gen3SiteController}. Like the filter
 * of Hosting's sites it runs before the S3 virtual-host filter, which would take the host for a bucket's.
 */
@Provider
@PreMatching
@Priority(16)
public class Gen3SiteFilter implements ContainerRequestFilter {

    static final String SITE_PATH = "/_amplifygen3-site";
    static final String VISIT_KEY = Gen3SiteFilter.class.getName() + ".visit";

    // Looked up on use: a pre-matching filter is made at build time, and the services hold a SecureRandom.
    private final Instance<Gen3Site> site;
    private final CurrentVertxRequest currentVertxRequest;

    @Inject
    public Gen3SiteFilter(Instance<Gen3Site> site, CurrentVertxRequest currentVertxRequest) {
        this.site = site;
        this.currentVertxRequest = currentVertxRequest;
    }

    /** A request to a site, with the path and query as the visitor sent them. The query is null without one. */
    record Visit(Hosted hosted, Instant at, String host, String rawPath, String rawQuery) {
    }

    @Override
    public void filter(ContainerRequestContext request) {
        String host = RequestHost.of(request);
        if (host == null || !Gen3Site.isSiteHost(host) || AmplifySiteFilter.isRouted(request)) {
            return;
        }
        Optional<Hosted> hosted = site.get().hosted(host);
        if (hosted.isEmpty()) {
            // No site's host, so it may be the name of a bucket.
            return;
        }
        String uri = currentVertxRequest.getCurrent().request().uri();
        int query = uri.indexOf('?');
        String rawPath = query < 0 ? uri : uri.substring(0, query);
        currentVertxRequest.getCurrent().put(VISIT_KEY,
                new Visit(hosted.get(), Instant.now(), host.replaceFirst(":\\d+$", ""),
                        rawPath.startsWith("/") ? rawPath : "/", query < 0 ? null : uri.substring(query + 1)));
        request.setProperty(AmplifySiteFilter.ROUTED_PROPERTY, Boolean.TRUE);
        request.setRequestUri(UriBuilder.fromUri(request.getUriInfo().getRequestUri())
                .replacePath(SITE_PATH).replaceQuery(null).build());
    }
}
