package io.floci.aws.services.ses;

import io.floci.aws.core.common.MemoizedSupplier;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.RoutedResource;
import io.floci.aws.services.iam.RequestBodyReader;
import jakarta.annotation.Priority;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.ext.Provider;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;

/**
 * Runs a v2 send that names a multi-region endpoint in the endpoint's primary Region. An SDK signs such a send for
 * every Region, so the signature does not say which one serves it. It comes after {@code AccountContextFilter}, whose
 * account the endpoint is looked up in, and before the request is authorized, so what IAM checks and what the send
 * uses are the same Region's. An endpoint that does not exist leaves the Region alone, and the send refuses it.
 */
@Provider
@Priority(Priorities.AUTHENTICATION - 50)
public class SesEndpointRegionFilter implements ContainerRequestFilter {

    // Resolved on first use: JAX-RS providers are built before the runtime config mappings exist.
    private final MemoizedSupplier<SesMultiRegionEndpointService> endpoints;
    private final RequestContext requestContext;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final ResourceInfo resourceInfo;

    @Inject
    public SesEndpointRegionFilter(Instance<SesMultiRegionEndpointService> endpoints, RequestContext requestContext,
                                   RegionResolver regionResolver, ObjectMapper objectMapper,
                                   @Context ResourceInfo resourceInfo) {
        this.endpoints = new MemoizedSupplier<>(endpoints::get);
        this.requestContext = requestContext;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.resourceInfo = resourceInfo;
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        if (!SesSendController.class.equals(RoutedResource.resourceClass(resourceInfo))) {
            return;
        }
        String body = new String(RequestBodyReader.buffer(ctx), StandardCharsets.UTF_8);
        String endpointId = SesV2Json.endpointId(objectMapper, body);
        if (endpointId != null) {
            endpoints.get().primaryRegion(endpointId)
                    .ifPresent(region -> requestContext.applyRegion(region, regionResolver));
        }
    }
}
