package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.RequestOperationResolver;
import io.floci.aws.core.common.ResteasyRequests;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.ext.Provider;

import java.util.List;
import java.util.Map;

/**
 * Reads the condition keys a request S3 decides itself carries for its own action, as {@code IamEnforcementFilter}
 * reads them for a signed request it decides ({@link IamConditionContextResolver#resolve(String, String, String,
 * ContainerRequestContext)}): under {@code enforce-auth} every request, and under IAM enforcement alone an anonymous
 * one. A bucket policy limiting an
 * action by the tags, headers or query string a request sends then decides it by them, whoever sends it. They are read
 * here, before the handler takes the body, and reach S3's checks with the request's authorization
 * ({@link S3Service.RequestAuthorization#requestKeys}).
 */
@Provider
@ApplicationScoped
// After IamEnforcementFilter, at the default priority, so a request IAM refuses is not read.
@Priority(Priorities.USER + 100)
public class S3RequestKeysFilter implements ContainerRequestFilter {

    private static final String PROPERTY = S3RequestKeysFilter.class.getName() + ".keys";

    private final S3Service s3Service;
    private final RequestOperationResolver operationResolver;
    private final IamConditionContextResolver conditionContextResolver;
    private final ResourceInfo resourceInfo;

    @Inject
    public S3RequestKeysFilter(S3Service s3Service, RequestOperationResolver operationResolver,
                               IamConditionContextResolver conditionContextResolver,
                               @Context ResourceInfo resourceInfo) {
        this.s3Service = s3Service;
        this.operationResolver = operationResolver;
        this.conditionContextResolver = conditionContextResolver;
        this.resourceInfo = resourceInfo;
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        if (!s3Service.checksAccess() || !S3SignatureFilterScope.routedToS3(resourceInfo) || !decidedByS3(ctx)) {
            return;
        }
        RequestOperationResolver.ResolvedOperation resolved = operationResolver.resolve(null, "s3", ctx, resourceInfo);
        if (resolved.action() == null) {
            return;
        }
        Map<String, List<String>> conditions = conditionContextResolver.resolve("s3", resolved.action(),
                resolved.operation(), ctx);
        if (conditions != null && !conditions.isEmpty()) {
            ctx.setProperty(PROPERTY, new S3Service.RequestKeys(resolved.action(), resolved.operation(), conditions));
        }
    }

    /**
     * Whether S3 checks this request itself ({@link S3Service#checksAccess(S3Service.RequestAuthorization)}), its
     * caller read as S3Controller reads it ({@link S3RequestAuthorizationParser#parseIfRequired}). Under IAM
     * enforcement alone S3 does not check again a request IAM decided, but one naming no SigV4 credential, a bearer
     * token say, is anonymous to S3, and S3 checks it.
     */
    private boolean decidedByS3(ContainerRequestContext ctx) {
        try {
            return s3Service.checksAccess(S3RequestAuthorizationParser.parseIfRequired(s3Service.isAuthEnforced(),
                    s3Service.checksAccess(), ctx.getHeaderString("Authorization"),
                    ResteasyRequests.queryParameters(ctx), ctx.getHeaderString("X-Amz-Security-Token")));
        } catch (AwsException ignored) {
            // The handler refuses a credential it cannot read before it checks anything.
            return false;
        }
    }

    /** The keys this filter read from {@code ctx}; null off a request, or for one it read none from. */
    static S3Service.RequestKeys of(ContainerRequestContext ctx) {
        return ctx != null && ctx.getProperty(PROPERTY) instanceof S3Service.RequestKeys keys ? keys : null;
    }
}
