package io.floci.aws.core.common;

import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.Priority;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.ext.Provider;
import org.jboss.resteasy.reactive.server.core.ResteasyReactiveRequestContext;

/**
 * Gives a request the query parameters the server left out before a filter reads them, since the operation of a Query
 * GET and the credential of a presigned URL may be among them. Once the request is matched, {@link QueryNameFilter}
 * does so again if its URI has been rewritten, and refuses it where access is checked.
 */
@Provider
@PreMatching
@Priority(2) // after MissingHostHeaderFilter (1), ahead of RepeatedHeaderFilter (3)
public class AllQueryParametersFilter implements ContainerRequestFilter {

    @Override
    public void filter(ContainerRequestContext ctx) {
        ResteasyReactiveRequestContext request = ResteasyRequests.of(ctx);
        RoutingContext routing = request == null ? null : request.unwrap(RoutingContext.class);
        if (routing != null) {
            QueryNameFilter.readAll(request, routing);
        }
    }
}
