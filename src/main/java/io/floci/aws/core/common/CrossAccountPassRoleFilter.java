package io.floci.aws.core.common;

import io.floci.aws.core.common.CrossAccountPassRoles.Passed;
import io.floci.aws.core.common.RequestOperationResolver.ResolvedOperation;
import io.floci.aws.core.common.auth.BedrockApiKeys;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;

import java.util.List;
import java.util.function.Supplier;

/**
 * Refuses a role, or a Lambda network connector, a request passes that its caller's account does not hold where the
 * operation's service refuses it ({@link CrossAccountPassRoles}), with the service's own answer, whether IAM
 * enforcement is on or not: the IAM user guide's "You can only use the PassRole permission to pass an IAM role to a
 * service that shares the same AWS account" is the service's rule, not a policy's.
 *
 * <p>Post-matching, so the operation is read from the route that will serve the call, as IAM enforcement reads it. It
 * runs after {@link IamEnforcementFilter}, which authorizes the operation itself first and leaves the values refused
 * here to this filter rather than decide {@code iam:PassRole} or {@code lambda:PassNetworkConnector} on them. An
 * operation whose service refuses a value only after checks of its own is left to the service, which refuses it there
 * whichever way the call comes ({@link CrossAccountPassRoles#ordered}). The roles are refused before the
 * connectors.
 */
@Provider
@ApplicationScoped
@Priority(Priorities.USER + 100)
public class CrossAccountPassRoleFilter implements ContainerRequestFilter {

    private final RegionResolver regionResolver;
    private final RequestOperationResolver operationResolver;
    private final ResolvedServiceCatalog catalog;
    private final PassedRoleLookups passedRoleLookups;
    private final ResourceInfo resourceInfo;

    @Inject
    public CrossAccountPassRoleFilter(RegionResolver regionResolver,
                                      RequestOperationResolver operationResolver, ResolvedServiceCatalog catalog,
                                      PassedRoleLookups passedRoleLookups, @Context ResourceInfo resourceInfo) {
        this.regionResolver = regionResolver;
        this.operationResolver = operationResolver;
        this.catalog = catalog;
        this.passedRoleLookups = passedRoleLookups;
        this.resourceInfo = resourceInfo;
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        if (ctx.getProperty(IamEnforcementFilter.RESOLVED_OPERATION_PROPERTY) instanceof String operation
                && !CrossAccountPassRoles.reads(operation)) {
            return;
        }
        ResolvedOperation resolved = resolve(ctx);
        if (resolved == null || !CrossAccountPassRoles.reads(resolved.operation())) {
            return;
        }
        String accountId = regionResolver.getAccountId();
        if (refused(ctx, resolved, Passed.ROLE, accountId, () -> PassedRoles.values(resolved.operation(), ctx,
                passedRoleLookups.in(regionResolver.getPartition(), accountId, regionResolver.getRegion()))
                .stream().map(PassedRoles.PassedRole::roleArn).toList())) {
            return;
        }
        refused(ctx, resolved, Passed.NETWORK_CONNECTOR, accountId,
                () -> PassedNetworkConnectors.named(resolved.operation(), ctx));
    }

    /**
     * Refuses the first of the {@code values} the request passes as {@code passed} that the operation's service
     * refuses here, before checks of its own. Returns true when the request was aborted.
     */
    private boolean refused(ContainerRequestContext ctx, ResolvedOperation resolved, Passed passed, String accountId,
                            Supplier<List<String>> values) {
        CrossAccountPassRoles.Answer answer = CrossAccountPassRoles.of(passed, resolved.operation()).orElse(null);
        if (answer == null || answer.ordered()) {
            // An ordered refusal is the service's to raise, after the checks it makes first.
            return false;
        }
        for (String value : values.get()) {
            CrossAccountPassRoles.Kind kind = CrossAccountPassRoles.kind(value, accountId);
            if (kind == null || !answer.refuses().contains(kind)) {
                continue;
            }
            CrossAccountPassRoles.Refusal refusal = new CrossAccountPassRoles.Refusal(answer.code(), answer.message(),
                    answer.status() != null ? answer.status()
                            : IamEnforcementFilter.accessDeniedStatus(resolved.credentialScope(), ctx));
            ctx.abortWith(response(refusal, resolved.credentialScope(), ctx));
            return true;
        }
        return false;
    }

    /**
     * The operation the request is for, as IAM enforcement resolves it: from the route that serves it, the service
     * its signature names deciding only between two APIs on one route. A request Floci serves unsigned, outside IAM
     * enforcement, is resolved for the service its protocol names, or by its REST route or its Query action alone;
     * null for one that names none of them.
     */
    private ResolvedOperation resolve(ContainerRequestContext ctx) {
        String auth = IamEnforcementFilter.requestAuthorization(ctx.getHeaderString("Authorization"),
                ctx.getUriInfo().getQueryParameters());
        String scope = SigV4CredentialScope.serviceName(auth).orElse(null);
        if (scope == null && ctx.getProperty(BedrockApiKeys.PROPERTY) instanceof BedrockApiKeys.ApiKey) {
            scope = BedrockApiKeys.SIGNING_NAME;
        }
        if (scope == null) {
            if (!(ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim)) {
                return null;
            }
            if (claim.service() != null) {
                scope = claim.service().externalKey();
            } else if (claim.protocol() == WireProtocol.REST) {
                return operationResolver.restRoute(ctx, resourceInfo);
            } else if (claim.protocol() != WireProtocol.AWS_QUERY) {
                return null;
            }
        }
        return operationResolver.resolve(auth, scope == null ? null : catalog.canonicalCredentialScope(scope), ctx,
                resourceInfo);
    }

    /** The refusal in the envelope the request's protocol reads, as the service's own errors are. */
    private Response response(CrossAccountPassRoles.Refusal refusal, String credentialScope,
                              ContainerRequestContext ctx) {
        boolean restXml = credentialScope != null && catalog.byCredentialScope(credentialScope)
                .filter(descriptor -> descriptor.supportsProtocol(ServiceProtocol.REST_XML)).isPresent();
        if (restXml) {
            return ProtocolErrorResponses.queryXml(refusal.code(), refusal.message(), refusal.status());
        }
        WireProtocol protocol = ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim
                ? claim.protocol() : null;
        return ProtocolErrorResponses.of(protocol, ctx, refusal.code(), refusal.code(), refusal.message(),
                refusal.status());
    }
}
