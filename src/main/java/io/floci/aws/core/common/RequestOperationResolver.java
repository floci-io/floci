package io.floci.aws.core.common;

import io.floci.aws.services.cloudfront.CloudFrontServingController;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.s3.S3ControlController;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ResourceInfo;

import java.util.List;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Works out which service a request reaches, the operation it calls there and the IAM action that operation is
 * authorized as, from the service that will actually handle it rather than the scope it was signed with.
 *
 * <p>Query traffic shares the dispatch resolver with {@link AwsQueryController}; a Smithy RPC v2 call takes the
 * service and operation its route dispatches; a JSON call the service its protocol claim names and the operation in
 * its {@code X-Amz-Target}; and REST traffic the JAX-RS resource class that won route matching, so a REST request is
 * never moved by an {@code X-Amz-Target} it carries.
 *
 * <p>The route is only known once JAX-RS has matched one, so it is called from a post-matching filter with that
 * request's {@link ResourceInfo}. Stateless, and safe to share between requests.
 */
@ApplicationScoped
public class RequestOperationResolver {

    private final IamActionRegistry actionRegistry;
    private final AwsQueryServiceResolver queryServiceResolver;
    private final ResourceArnBuilder arnBuilder;
    private final ResolvedServiceCatalog catalog;

    @Inject
    public RequestOperationResolver(IamActionRegistry actionRegistry,
                                    AwsQueryServiceResolver queryServiceResolver,
                                    ResourceArnBuilder arnBuilder,
                                    ResolvedServiceCatalog catalog) {
        this.actionRegistry = actionRegistry;
        this.queryServiceResolver = queryServiceResolver;
        this.arnBuilder = arnBuilder;
        this.catalog = catalog;
    }

    /**
     * Resolves both the IAM namespace and action from the service that will actually handle the request.
     *
     * @param auth         the request's {@code Authorization} header, or the {@code Credential=} string built from a
     *                     presigned URL, which the Query dispatch reads the signing service from
     * @param claimedScope the canonical credential scope the request is signed with, kept when no service is found
     * @param ctx          the request, after route matching
     * @param resourceInfo the matched route, or {@code null} when none matched
     */
    public ResolvedOperation resolve(String auth, String claimedScope, ContainerRequestContext ctx,
                                     ResourceInfo resourceInfo) {
        if (resourceInfo != null && CloudFrontServingController.class.equals(resourceInfo.getResourceClass())) {
            // A distribution serves its viewers without IAM: CloudFront evaluates no viewer signature, and one it
            // forwards to an S3 origin is checked there, against the origin's object, not this request's path.
            return new ResolvedOperation(claimedScope, null);
        }
        Object claimValue = ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY);
        // Form POSTs are also recognized without a claim; GET dispatch requires the Query claim.
        if (IamActionRegistry.isQueryRequest(ctx)) {
            String queryAction = actionRegistry.queryAction(ctx);
            if (queryAction == null || queryAction.isBlank()) {
                return new ResolvedOperation(claimedScope, null);
            }
            String service = queryServiceResolver.resolve(auth, queryAction, actionRegistry.queryVersion(ctx));
            String servingScope = catalog.byExternalKey(service)
                    .map(descriptor -> iamServiceScope(descriptor, claimedScope))
                    .orElseGet(() -> catalog.canonicalCredentialScope(service));
            String action = IamAuthorizedActions.actionFor(servingScope, queryAction);
            return new ResolvedOperation(servingScope, action,
                    IamActionRegistry.operationOf(servingScope, queryAction, action));
        }

        // Read from the route rather than the claim: a path the claim filter takes for RPC v2 can
        // reach another route, and an X-Amz-Target header names an operation this endpoint ignores.
        ProtocolClaim rpcV2Route = rpcV2RouteClaim(ctx, resourceInfo);
        if (rpcV2Route != null) {
            if (rpcV2Route.service() == null) {
                return new ResolvedOperation(claimedScope, null); // no service: the endpoint answers 404
            }
            String servingScope = iamServiceScope(rpcV2Route.service(), claimedScope);
            String action = actionRegistry.resolveOperation(servingScope, rpcV2Route.operation(), ctx);
            return new ResolvedOperation(servingScope, action,
                    IamActionRegistry.operationOf(servingScope, rpcV2Route.operation(), action));
        }

        ResolvedOperation routeOperation = restRoute(ctx, resourceInfo, claimedScope);
        if (routeOperation != null) {
            return routeOperation;
        }
        ResolvedOperation unmodeledRoute = unmodeledRoute(ctx, resourceInfo);
        if (unmodeledRoute != null) {
            // Never an operation of the service it is signed for: S3's PutObject takes IoT's PUT /rules/{ruleName} too.
            return unmodeledRoute;
        }

        // A REST request is authorized by its route alone, never by an X-Amz-Target it carries.
        boolean rest = claimValue instanceof ProtocolClaim claim && claim.protocol() == WireProtocol.REST;
        String servingScope = actionRegistry.routedScope(servingCredentialScope(claimedScope, ctx));
        if (rest) {
            return operationForRoute(servingScope, ctx, resourceInfo);
        }
        String targetOperation = IamActionRegistry.targetOperation(ctx);
        String action = actionRegistry.resolve(servingScope, ctx);
        return targetOperation == null ? new ResolvedOperation(servingScope, action)
                : new ResolvedOperation(servingScope, action,
                        IamActionRegistry.operationOf(servingScope, targetOperation, action));
    }

    /**
     * The claim of a call JAX-RS routed to the Smithy RPC v2 endpoint, made from the service and
     * operation in the route's path parameters, which are what that endpoint dispatches. Null for
     * any other request.
     */
    ProtocolClaim rpcV2RouteClaim(ContainerRequestContext ctx, ResourceInfo resourceInfo) {
        if (resourceInfo == null || !AwsJsonCborController.class.equals(resourceInfo.getResourceClass())) {
            return null;
        }
        return ProtocolClaimer.rpcV2RouteClaim(catalog, ctx.getUriInfo().getPathParameters());
    }

    /**
     * The action a REST request's matched route maps to, read from the route alone. Null for any
     * other request, and for a route that maps no action.
     */
    ResolvedOperation restRoute(ContainerRequestContext ctx, ResourceInfo resourceInfo) {
        return restRoute(ctx, resourceInfo, null);
    }

    /**
     * As {@link #restRoute(ContainerRequestContext, ResourceInfo)}, read first under {@code claimedScope}, the
     * namespace the request is signed for, when its service is signed for it: a service serving two APIs on one path
     * serves the one the caller signed for. IoT serves its control plane's DescribeJobExecution and its Jobs data
     * plane's on {@code GET /things/{thingName}/jobs/{jobId}}, authorized as {@code iot:DescribeJobExecution} and
     * {@code iotjobsdata:DescribeJobExecution}.
     */
    ResolvedOperation restRoute(ContainerRequestContext ctx, ResourceInfo resourceInfo, String claimedScope) {
        return restRoute(ctx, resourceInfo, claimedScope, ResolvedOperation::action);
    }

    /**
     * The operation a REST request's matched route is, and the action it is checked as, as
     * {@link #restRoute(ContainerRequestContext, ResourceInfo)} reads them, whether or not an action maps the route:
     * the operation a handler serving several on one route serves, S3's {@code DeleteObjects} among them, which maps no
     * action of its own, AWS checking {@code s3:DeleteObject} on each object it names. Null for any other request, and
     * for a route matching no operation.
     */
    ResolvedOperation servedRestRoute(ContainerRequestContext ctx, ResourceInfo resourceInfo) {
        return restRoute(ctx, resourceInfo, null, ResolvedOperation::operation);
    }

    /** The route as {@code kept} reads it: a route it gives nothing of is no route. */
    private ResolvedOperation restRoute(ContainerRequestContext ctx, ResourceInfo resourceInfo, String claimedScope,
                                        Function<ResolvedOperation, String> kept) {
        if (!(ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim)
                || claim.protocol() != WireProtocol.REST
                || resourceInfo == null || resourceInfo.getResourceClass() == null) {
            return null;
        }
        Class<?> resourceClass = resourceInfo.getResourceClass();
        if (SharedTagsController.class.equals(resourceClass) || V1TagsController.class.equals(resourceClass)) {
            return taggedServiceOperation(ctx, resourceInfo);
        }
        if (S3ControlController.class.equals(resourceClass)) {
            return s3ControlOperation(ctx, resourceInfo);
        }
        return restOperation(catalog.servicesOf(resourceClass), ctx, resourceInfo, claimedScope, kept);
    }

    /**
     * The service of a REST request sent to a path its AWS model gives with a method the model does not give there, as
     * IoT's {@code PUT /rules/{ruleName}}, a Floci route for what AWS creates with a {@code POST}. No operation is such
     * a request, so it carries no action: nothing can grant it. Null for any other request: one whose method the model
     * gives on the path, whether or not an action maps it, one on a path no model gives, as the paths unsigned by
     * design are, and an {@code OPTIONS}, which runs nothing.
     */
    ResolvedOperation unmodeledRoute(ContainerRequestContext ctx, ResourceInfo resourceInfo) {
        if (!(ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim)
                || claim.protocol() != WireProtocol.REST || resourceInfo == null
                || HttpMethod.OPTIONS.equalsIgnoreCase(ctx.getMethod())) {
            return null;
        }
        List<String> scopes = routeScopes(catalog.servicesOf(resourceInfo.getResourceClass()));
        if (scopes.stream().anyMatch(scope -> actionRegistry.givesMethod(scope, ctx))) {
            return null;
        }
        return scopes.stream()
                .filter(scope -> actionRegistry.takesPath(scope, ctx))
                .findFirst()
                .map(scope -> new ResolvedOperation(scope, null))
                .orElse(null);
    }

    /**
     * A shared tagging route hands the request to the service its ARN names, so it is checked as that
     * service whatever scope it is signed with. A service whose routes map no action for it leaves it unchecked,
     * as any route that maps none; an ARN naming no service Floci serves, which the controller refuses, is left
     * to the signing scope.
     */
    private ResolvedOperation taggedServiceOperation(ContainerRequestContext ctx, ResourceInfo resourceInfo) {
        String arn = arnBuilder.taggedArn(ctx);
        if (!AwsArnUtils.isArn(arn)) {
            return null;
        }
        String service = AwsArnUtils.parse(arn).service();
        return catalog.byCredentialScope(service)
                .map(descriptor -> {
                    ResolvedOperation operation = restOperation(List.of(descriptor), ctx, resourceInfo, null,
                            ResolvedOperation::action);
                    return operation != null
                            ? operation
                            : new ResolvedOperation(catalog.canonicalCredentialScope(service), null);
                })
                .orElse(null);
    }

    /**
     * S3 Control's routes are the {@code s3control} model's, signed for {@code s3} as S3's are, though its controller
     * belongs to no service's descriptor, since S3 Control answers in an error envelope of its own.
     */
    private ResolvedOperation s3ControlOperation(ContainerRequestContext ctx, ResourceInfo resourceInfo) {
        ResolvedOperation operation = operationForRoute("s3", ctx, resourceInfo);
        return operation.action() != null ? operation : null;
    }

    private ResolvedOperation restOperation(List<ServiceDescriptor> services, ContainerRequestContext ctx,
                                            ResourceInfo resourceInfo, String claimedScope,
                                            Function<ResolvedOperation, String> kept) {
        List<String> scopes = routeScopes(services);
        String signedFor = claimedScope == null ? null : actionRegistry.routedScope(claimedScope);
        return Stream.concat(Stream.ofNullable(signedFor).filter(scopes::contains), scopes.stream())
                .distinct()
                .map(scope -> operationForRoute(scope, ctx, resourceInfo))
                .filter(operation -> kept.apply(operation) != null)
                .findFirst()
                .orElse(null);
    }

    /** The scopes the services' routes are read under, in one order whatever the services'. */
    private List<String> routeScopes(List<ServiceDescriptor> services) {
        return services.stream()
                .flatMap(service -> service.routeScopes().stream())
                .map(catalog::canonicalCredentialScope)
                .map(actionRegistry::routedScope)
                .distinct()
                .sorted()
                .toList();
    }

    private ResolvedOperation operationForRoute(String scope, ContainerRequestContext ctx,
                                                ResourceInfo resourceInfo) {
        String matched = actionRegistry.resolveMatchedRoute(scope, resourceInfo);
        if (matched != null) {
            return new ResolvedOperation(scope, matched, actionRegistry.matchedRouteOperation(scope, resourceInfo));
        }
        String action = actionRegistry.resolveRoute(scope, ctx);
        return new ResolvedOperation(scope, action, actionRegistry.operationForRoute(scope, action, ctx));
    }

    /**
     * The scope of the service that will actually serve this request, which is not always the one
     * the caller signed for. Everything keyed by scope (the action, its ARNs, its condition keys)
     * has to describe the service that runs, or a policy naming that service never matches.
     *
     * <p>Only the claim decides this, never {@code X-Amz-Target} read directly: the target routes
     * a request solely under the conditions {@link ProtocolClaimer} applies, and reading it here
     * would let a header attached to, say, an S3 request move the authorization to another
     * service while S3 still served it.
     *
     * <p>{@link WireProtocol#AWS_QUERY} is resolved before this method by
     * {@link #resolve(String, String, ContainerRequestContext, ResourceInfo)}, which shares
     * {@link AwsQueryServiceResolver} with the controller so IAM enforcement follows the service
     * that will handle the request.
     */
    private String servingCredentialScope(String claimedScope, ContainerRequestContext ctx) {
        if (ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim
                && claim.service() != null
                && claim.protocol() != WireProtocol.AWS_QUERY) {
            return iamServiceScope(claim.service(), claimedScope);
        }
        return claimedScope;
    }

    /**
     * The descriptor's own namespace, keeping {@code claimedScope}, a namespace, when the descriptor accepts a scope
     * of that namespace: Cloud Control signs {@code cloudcontrolapi}, authorized under {@code cloudformation}.
     */
    private String iamServiceScope(ServiceDescriptor descriptor, String claimedScope) {
        if (descriptor.credentialScopes().stream().map(catalog::canonicalCredentialScope)
                .anyMatch(scope -> scope.equals(claimedScope))) {
            return claimedScope;
        }
        // The service's own key, not just any scope it signs under: pricing accepts both
        // "pricing" and "api.pricing", and only the former is the namespace its policies name.
        // Sorting the rest keeps the choice stable, since credentialScopes is a Set.of whose
        // iteration order changes per JVM run.
        if (descriptor.credentialScopes().contains(descriptor.externalKey())) {
            return catalog.canonicalCredentialScope(descriptor.externalKey());
        }
        return descriptor.credentialScopes().stream()
                .filter(scope -> scope.equals(catalog.canonicalCredentialScope(scope)))
                .sorted()
                .findFirst()
                .orElse(descriptor.credentialScopes().stream().map(catalog::canonicalCredentialScope).sorted()
                        .findFirst().orElse(catalog.canonicalCredentialScope(descriptor.externalKey())));
    }

    /**
     * The scope and action a request is authorized as, and the operation it calls as
     * {@code <namespace>:<Operation>}, which differs from the action for one AWS authorizes under another name.
     * A modeled REST route retains its operation when AWS authorizes it under another action name. The action is
     * {@code null} when nothing maps the request, and so is the operation when nothing names one.
     */
    public record ResolvedOperation(String credentialScope, String action, String operation) {
        ResolvedOperation(String credentialScope, String action) {
            this(credentialScope, action, action);
        }
    }
}
