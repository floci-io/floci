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
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Routes a visitor of a Gen 3 site, by the {@code Host} of the request, to {@link Gen3SiteController}. Like the filter
 * of Hosting's sites it runs before the S3 virtual-host filter, which would take the host for a bucket's.
 */
@Provider
@PreMatching
@Priority(16)
public class Gen3SiteFilter implements ContainerRequestFilter {

    static final String SITE_PATH = "/_amplifygen3-site";
    static final String SIGN_IN_PATH = "/_amplifygen3-sign-in";
    static final String VISIT_KEY = Gen3SiteFilter.class.getName() + ".visit";

    private static final Pattern SIGN_IN_HOST = Pattern.compile(
            "auth\\.amplify\\.(?:app|localhost(?:\\.floci\\.io)?)(?::\\d+)?", Pattern.CASE_INSENSITIVE);
    private static final String SIGN_IN_HOST_START = "auth.amplify.";
    private static final Set<String> SIGN_IN_PATHS = Set.of(Gen3SignIn.CALLBACK_PATH, Gen3SignIn.TEAM_PATH);

    // Looked up on use: a pre-matching filter is made at build time, and the services hold a SecureRandom.
    private final Instance<Gen3Site> site;
    private final CurrentVertxRequest currentVertxRequest;

    @Inject
    public Gen3SiteFilter(Instance<Gen3Site> site, CurrentVertxRequest currentVertxRequest) {
        this.site = site;
        this.currentVertxRequest = currentVertxRequest;
    }

    /**
     * A request to a site, with the path and query as the visitor sent them. The query is null without one.
     *
     * @param authority the host with its port
     */
    record Visit(Hosted hosted, Instant at, String authority, String rawPath, String rawQuery) {

        String host() {
            return RequestHost.withoutPort(authority);
        }
    }

    @Override
    public void filter(ContainerRequestContext request) {
        String host = RequestHost.of(request);
        if (host == null || AmplifySiteFilter.isRouted(request)) {
            return;
        }
        // The host first: the path makes RESTEasy build the request's URI, and nearly no request is for this host.
        if (host.regionMatches(true, 0, SIGN_IN_HOST_START, 0, SIGN_IN_HOST_START.length())
                && SIGN_IN_HOST.matcher(host).matches()) {
            String path = request.getUriInfo().getRequestUri().getPath();
            if (SIGN_IN_PATHS.contains(path)) {
                route(request,
                        UriBuilder.fromUri(request.getUriInfo().getRequestUri()).replacePath(SIGN_IN_PATH + path));
                return;
            }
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
                new Visit(hosted.get(), Instant.now(), host,
                        rawPath.startsWith("/") ? rawPath : "/", query < 0 ? null : uri.substring(query + 1)));
        route(request, UriBuilder.fromUri(request.getUriInfo().getRequestUri()).replacePath(SITE_PATH)
                .replaceQuery(null));
    }

    private static void route(ContainerRequestContext request, UriBuilder uri) {
        request.setProperty(AmplifySiteFilter.ROUTED_PROPERTY, Boolean.TRUE);
        request.setRequestUri(uri.build());
    }
}
