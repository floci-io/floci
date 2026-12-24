package io.floci.aws.services.s3;

import io.floci.aws.core.common.AccessPointRequests;
import io.floci.aws.core.common.AwsRequestIds;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.RequestOperationResolver;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.s3.model.S3AccessPoint;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;

/**
 * Matches an S3 request to its operation as IAM matches it, after routing and before IAM checks it, and records it
 * ({@link RequestContext#getS3AccessPointOperation}), which says what the request, or a copy's source, is checked on
 * through an access point. Refuses a request made through an access point ({@link S3VirtualHostFilter} routes it to
 * the bucket) matched to an operation none may be made through: those botocore documents as taking an access point in
 * the bucket's place, and those the user guide's table of operations compatible with access points gives supported,
 * are ({@link AccessPointRequests#servedThrough}). Refuses one made over a connection the access point does not allow
 * ({@link S3AccessPointService#allows}): S3 "rejects any request made to the access point that doesn't originate from
 * that VPC".
 */
@Provider
@ApplicationScoped
// Before IamEnforcementFilter, which runs at the default priority.
@Priority(Priorities.USER - 1)
public class S3AccessPointOperationFilter implements ContainerRequestFilter {

    private final RequestContext requestContext;
    private final RequestOperationResolver operationResolver;
    private final ResourceInfo resourceInfo;
    private final Instance<S3AccessPointService> accessPoints;
    private final S3Service s3Service;
    private final CurrentVertxRequest currentVertxRequest;

    @Inject
    public S3AccessPointOperationFilter(RequestContext requestContext, RequestOperationResolver operationResolver,
                                        @Context ResourceInfo resourceInfo, Instance<S3AccessPointService> accessPoints,
                                        S3Service s3Service, CurrentVertxRequest currentVertxRequest) {
        this.requestContext = requestContext;
        this.operationResolver = operationResolver;
        this.resourceInfo = resourceInfo;
        this.accessPoints = accessPoints;
        this.s3Service = s3Service;
        this.currentVertxRequest = currentVertxRequest;
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        if (!S3SignatureFilterScope.routedToS3(resourceInfo)) {
            return;
        }
        RequestOperationResolver.ResolvedOperation resolved = operationResolver.resolve(null, "s3", ctx, resourceInfo);
        // S3's own checks of the request pair its resources with the access point's as IAM does, by its operation: the
        // one botocore's model gives its route where IAM checks it as no action of its own, as DeleteObjects, whose
        // keys are each checked as a DeleteObject.
        String operation = resolved.operation() != null ? resolved.operation()
                : IamActionRegistry.routeOperation("s3", ctx)
                        .map(route -> IamActionRegistry.operationOf("s3", route, null))
                        .orElse(null);
        // A browser POST upload matches no modeled operation; it is served as the one the generated table gives it,
        // so it is checked on the object through the access point, and on its connection, as that operation is.
        if (operation == null && browserUpload(ctx)) {
            operation = IamAuthorizedActions.postObjectFields();
        }
        requestContext.setS3AccessPointOperation(operation);
        String accessPointArn = requestContext.getS3AccessPointArn();
        if (accessPointArn == null) {
            return;
        }
        // A request matched to no operation, a CORS preflight, runs none to refuse.
        if (operation != null && !AccessPointRequests.servedThrough(operation)) {
            ctx.abortWith(unsupported(ctx));
            return;
        }
        S3AccessPointService service = S3AccessPointLookup.resolveService(accessPoints);
        S3AccessPoint accessPoint = service == null ? null : service.findByArn(accessPointArn).orElse(null);
        // The gateway endpoint is found for the action's service, or the operation's for a request IAM checks as no
        // action of its own, as DeleteObjects, whose keys are each checked on the connection as a DeleteObject, or the
        // access point's for a CORS preflight, which runs neither.
        String routedAs = resolved.action() != null ? resolved.action() : operation;
        if (accessPoint != null && !s3Service.connectionAllowedBy(accessPoint,
                RequestConnection.ofCurrent(currentVertxRequest), routedAs)) {
            ctx.abortWith(accessDenied());
        }
    }

    /** Whether the request is a POST to a bucket, naming no key, that S3 serves as a browser upload. */
    private static boolean browserUpload(ContainerRequestContext ctx) {
        return HttpMethod.POST.equals(ctx.getMethod()) && !ctx.getUriInfo().getPathParameters().containsKey("key")
                && S3Controller.browserUpload(ctx.getHeaderString(HttpHeaders.CONTENT_TYPE));
    }

    private static Response accessDenied() {
        String xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("Error")
                .elem("Code", "AccessDenied")
                .elem("Message", "Access Denied")
                .elem("RequestId", AwsRequestIds.current())
                .end("Error")
                .build();
        return Response.status(403).type(MediaType.APPLICATION_XML).entity(xml).build();
    }

    /**
     * The refusal of an operation no access point serves: a {@code DELETE} naming no sub-resource, the access point
     * itself, is a method S3 does not allow against it.
     */
    private static Response unsupported(ContainerRequestContext ctx) {
        String rawQuery = ctx.getUriInfo().getRequestUri().getRawQuery();
        if (HttpMethod.DELETE.equals(ctx.getMethod()) && (rawQuery == null || rawQuery.isEmpty())) {
            String xml = new XmlBuilder()
                    .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                    .start("Error")
                    .elem("Code", "MethodNotAllowed")
                    .elem("Message", "The specified method is not allowed against this resource.")
                    .elem("Method", ctx.getMethod())
                    .elem("RequestId", AwsRequestIds.current())
                    .end("Error")
                    .build();
            return Response.status(405).type(MediaType.APPLICATION_XML).entity(xml).build();
        }
        String xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("Error")
                .elem("Code", "InvalidRequest")
                .elem("Message", "The specified operation is not supported for access points.")
                .elem("RequestId", AwsRequestIds.current())
                .end("Error")
                .build();
        return Response.status(400).type(MediaType.APPLICATION_XML).entity(xml).build();
    }
}
