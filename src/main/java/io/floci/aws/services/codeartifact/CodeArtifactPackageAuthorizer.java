package io.floci.aws.services.codeartifact;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.services.codeartifact.CodeArtifactService.AuthorizationTokenScope;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.PackageEndpointCheck;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.TokenCreator;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The checks a package manager's requests to a repository's endpoint pass under IAM enforcement. A request carries a
 * token GetAuthorizationToken issued rather than a signature, and the token stands for the caller it was issued to
 * ({@link TokenCreator}): each request is decided on that caller's current policies beside the repository's and the
 * domain's own, for the actions the generated IAM table names ({@link IamAuthorizedActions#packageEndpointReads}). A
 * read needs what the CodeArtifact user guide's permissions reference says, "codeartifact:ReadFromRepository
 * Required to read from a repository using a package manager client", on the repository. A caller allowed the token
 * but not the read is refused, and a caller whose policies have since been changed to deny it, or who has been
 * deleted, is refused the token's next use: "If you used long-term IAM user credentials to create the access token,
 * you must modify the user's policy to deny access, or delete the IAM user". Nothing is checked with IAM enforcement
 * off.
 */
@ApplicationScoped
public class CodeArtifactPackageAuthorizer {

    private static final String NAMESPACE = "codeartifact";

    private final IamEnforcementFilter iamEnforcement;
    private final RoleResourceAccessAuthorizer access;
    private final IamConditionContextResolver conditionContext;
    private final CodeArtifactService service;
    private final CurrentVertxRequest currentVertxRequest;

    @Inject
    public CodeArtifactPackageAuthorizer(IamEnforcementFilter iamEnforcement, RoleResourceAccessAuthorizer access,
                                         IamConditionContextResolver conditionContext, CodeArtifactService service,
                                         CurrentVertxRequest currentVertxRequest) {
        this.iamEnforcement = iamEnforcement;
        this.access = access;
        this.conditionContext = conditionContext;
        this.service = service;
        this.currentVertxRequest = currentVertxRequest;
    }

    /** Whether a package manager's requests are checked at all, which they are only under IAM enforcement. */
    public boolean checksPackageRequests() {
        return iamEnforcement.enforces();
    }

    /**
     * The caller a token issued for a request signed with {@code authorization} stands for, or null with IAM
     * enforcement off, where its uses are not checked. {@code authorization} is the request's credential as
     * {@link IamEnforcementFilter#requestAuthorization} gives it, whether the header or the query string signed it.
     */
    public TokenCreator creatorOf(String authorization) {
        return iamEnforcement.enforces() ? iamEnforcement.signedCaller(authorization).orElse(null) : null;
    }

    /**
     * Refuses a read of {@code repository} of {@code domain} through its endpoint that {@link #readRefusal} refuses, as
     * a package manager is refused what its token's caller is not allowed: 403 Forbidden, with the access denied
     * message as its body. A token that is no live one for the domain stays 401, before this.
     */
    public void requireRead(AuthorizationTokenScope scope, String domain, String repository) {
        readRefusal(scope, domain, repository, RequestConnection.ofCurrent(currentVertxRequest)).ifPresent(message -> {
            throw new ForbiddenException(Response.status(Response.Status.FORBIDDEN).type(MediaType.TEXT_PLAIN)
                    .entity(message).build());
        });
    }

    /**
     * Why the token {@code scope} stands for may not read from {@code repository} of {@code domain} through its
     * endpoint, as the message an access denied answer carries, or nothing when it may. The repository is named by its
     * ARN in the token's account and Region whether or not it exists, as the check comes before CodeArtifact looks for
     * it. A token naming no caller is refused, as is a read the generated table names no action for or checks on a
     * resource type other than the repository a read names. The read's {@code connection} gives the decision its
     * address and transport keys ({@link IamConditionContextResolver#putConnectionKeys}).
     */
    public Optional<String> readRefusal(AuthorizationTokenScope scope, String domain, String repository,
                                        RequestConnection connection) {
        if (!iamEnforcement.enforces()) {
            return Optional.empty();
        }
        TokenCreator creator = scope.creator();
        if (creator == null) {
            return Optional.of("The authorization token names no caller IAM knows.");
        }
        List<PackageEndpointCheck> reads = IamAuthorizedActions.packageEndpointReads(NAMESPACE);
        if (reads.isEmpty()) {
            return Optional.of("The generated IAM tables name no action a package manager's reads are checked for.");
        }
        String repositoryArn = service.repositoryArn(scope.region(), scope.owner(), domain, repository);
        String named = IamConditionContextResolver.resourceType(NAMESPACE, repositoryArn);
        for (PackageEndpointCheck read : reads) {
            if (!read.resourceType().equals(named)) {
                return Optional.of("The generated IAM tables check a package manager's reads on a "
                        + read.resourceType() + ", which a read of a repository's endpoint names none of.");
            }
            Map<String, List<String>> context = new LinkedHashMap<>(conditionContext.withResourceContext(Map.of(),
                    read.action(), repositoryArn));
            IamConditionContextResolver.putConnectionKeys(context, connection);
            Optional<String> refused = access.creatorRefusal(creator, read.action(), repositoryArn, scope.region(),
                    context);
            if (refused.isPresent()) {
                return refused;
            }
        }
        return Optional.empty();
    }
}
