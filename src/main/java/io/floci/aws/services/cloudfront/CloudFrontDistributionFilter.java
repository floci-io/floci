package io.floci.aws.services.cloudfront;

import io.floci.aws.core.common.RequestHost;
import io.floci.aws.core.common.RequestUriRewrite;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.Priority;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

import java.net.URI;

/**
 * Routes viewer requests addressed to a CloudFront distribution's domain to the distribution
 * request-serving controller.
 *
 * <p>When a request arrives with a {@code Host} header matching a distribution's assigned
 * CloudFront domain name ({@code <id>.cloudfront.net}) or one of its alternate domain names
 * (CNAME aliases), this filter rewrites the request URI to
 * {@code /_cloudfront/{distributionId}{rawPath}} so {@link CloudFrontServingController} can resolve
 * the matching origin and return the content — mirroring how CloudFront fronts an S3 or custom
 * origin.
 *
 * <p>Runs at priority 15: after the Lambda function URL (5) and API Gateway custom domain (10)
 * filters, but before the S3 virtual-host filter (default 5000), so a distribution or alias host
 * is not mistaken for an S3 virtual-hosted bucket.
 */
@Provider
@PreMatching
@Priority(15)
public class CloudFrontDistributionFilter implements ContainerRequestFilter {

    public static final String ROUTED_PROPERTY = CloudFrontDistributionFilter.class.getName() + ".routed";
    /**
     * The routing-context key holding the distribution this filter resolved for the request, a tenant's copy for a
     * tenant's domain, so the serving controller does not resolve the host a second time.
     */
    public static final String DISTRIBUTION_KEY = CloudFrontDistributionFilter.class.getName() + ".distribution";
    private static final Logger LOG = Logger.getLogger(CloudFrontDistributionFilter.class);

    // A @PreMatching filter is wired into the request pipeline at build time, so holding the
    // CloudFrontService proxy directly would place it in the native-image build heap — illegal because
    // CloudFrontService is initialized at image run time (it uses SecureRandom). Inject a lazy Instance
    // and resolve the bean per request instead.
    private final Instance<CloudFrontService> service;
    private final CurrentVertxRequest currentVertxRequest;

    @Inject
    public CloudFrontDistributionFilter(Instance<CloudFrontService> service, CurrentVertxRequest currentVertxRequest) {
        this.service = service;
        this.currentVertxRequest = currentVertxRequest;
    }

    @Override
    public void filter(ContainerRequestContext requestContext) {
        String host = RequestHost.of(requestContext);
        if (host == null) {
            return;
        }

        CloudFrontService cloudFront = service.get();
        if (!cloudFront.hasDistributions()) {
            return;
        }

        Distribution dist = cloudFront.findByHost(host);
        if (dist == null) {
            return;
        }
        if (dist.getConfig() == null || !dist.getConfig().isEnabled()) {
            requestContext.abortWith(Response.status(404).build());
            return;
        }

        URI originalUri = requestContext.getUriInfo().getRequestUri();
        String rawPath = originalUri.getRawPath();
        if (rawPath == null || rawPath.isEmpty()) {
            rawPath = "/";
        }

        // The serving controller lives at /_cloudfront/{distId}/{proxy:.*}; the leading slash from
        // rawPath supplies the separator (root "/" becomes /_cloudfront/{id}/).
        String newPath = "/_cloudfront/" + dist.getId() + rawPath;

        StringBuilder rewritten = new StringBuilder();
        if (originalUri.getScheme() != null) {
            rewritten.append(originalUri.getScheme()).append("://").append(originalUri.getRawAuthority());
        }
        rewritten.append(newPath);
        if (originalUri.getRawQuery() != null) {
            rewritten.append('?').append(originalUri.getRawQuery());
        }
        URI newUri = URI.create(rewritten.toString());

        LOG.debugv("CloudFront distribution routing: {0}{1} -> {2}", host, rawPath, newUri.getPath());
        requestContext.setProperty(ROUTED_PROPERTY, Boolean.TRUE);
        RoutingContext routingContext = currentVertxRequest.getCurrent();
        if (routingContext != null) {
            routingContext.put(DISTRIBUTION_KEY, dist);
        }
        RequestUriRewrite.apply(requestContext, newUri);
    }
}
