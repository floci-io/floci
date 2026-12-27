package io.floci.aws.services.amplify;

import io.floci.aws.core.common.RequestHost;
import io.floci.aws.services.amplify.AmplifyService.HostedApp;
import io.floci.aws.services.amplify.AmplifyService.HostedBranch;
import io.floci.aws.services.apigateway.ApiGatewayCustomDomainFilter;
import io.floci.aws.services.cloudfront.CloudFrontDistributionFilter;
import io.floci.aws.services.cognito.CognitoCustomDomainFilter;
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
import java.util.Locale;
import java.util.Optional;

/**
 * Routes a visitor of a branch's site, by the {@code Host} of the request, to {@link AmplifySiteController}. It runs
 * before the S3 virtual-host filter, which would take the host for a bucket's.
 */
@Provider
@PreMatching
@Priority(16)
public class AmplifySiteFilter implements ContainerRequestFilter {

    /** Set on a request that is routed to a site, for the filters that route by host after this one. */
    public static final String ROUTED_PROPERTY = AmplifySiteFilter.class.getName() + ".routed";
    static final String SITE_PATH = "/_amplify-site";
    static final String VISIT_KEY = AmplifySiteFilter.class.getName() + ".visit";

    private static final String SITE_DOMAIN = ".amplifyapp.";

    // Looked up on use: a pre-matching filter is made at build time, and the service holds a SecureRandom.
    private final Instance<AmplifyService> amplify;
    private final CurrentVertxRequest currentVertxRequest;

    @Inject
    public AmplifySiteFilter(Instance<AmplifyService> amplify, CurrentVertxRequest currentVertxRequest) {
        this.amplify = amplify;
        this.currentVertxRequest = currentVertxRequest;
    }

    /** A request to a site, as the visitor sent it. The branch is empty when the app has none of the host's name. */
    record Visit(HostedApp app, Optional<HostedBranch> branch, Instant at, String host, String rawPath,
                 String rawQuery) {
    }

    /** Whether a filter for custom domains or distributions, which run before this one, took the request. */
    private static boolean isRouted(ContainerRequestContext request) {
        return Boolean.TRUE.equals(request.getProperty(ApiGatewayCustomDomainFilter.ROUTED_PROPERTY))
                || Boolean.TRUE.equals(request.getProperty(CloudFrontDistributionFilter.ROUTED_PROPERTY))
                || request.getProperty(CognitoCustomDomainFilter.POOL_PROPERTY) != null;
    }

    @Override
    public void filter(ContainerRequestContext request) {
        String host = RequestHost.of(request);
        if (host == null || !host.toLowerCase(Locale.ROOT).contains(SITE_DOMAIN) || isRouted(request)) {
            return;
        }
        Optional<HostedApp> app = amplify.get().hostedApp(host);
        if (app.isEmpty()) {
            // No site's host, so it may be the name of a bucket.
            return;
        }
        String uri = currentVertxRequest.getCurrent().request().uri();
        int query = uri.indexOf('?');
        String rawPath = query < 0 ? uri : uri.substring(0, query);
        currentVertxRequest.getCurrent().put(VISIT_KEY, new Visit(app.get(),
                amplify.get().hostedBranch(app.get()), Instant.now(), host.replaceFirst(":\\d+$", ""),
                rawPath.startsWith("/") ? rawPath : "/",
                query < 0 ? null : uri.substring(query + 1)));
        request.setProperty(ROUTED_PROPERTY, Boolean.TRUE);
        request.setRequestUri(UriBuilder.fromUri(request.getUriInfo().getRequestUri())
                .replacePath(SITE_PATH).replaceQuery(null).build());
    }
}
