package io.floci.aws.services.codeartifact;

import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.services.codeartifact.CodeArtifactService.AuthorizationTokenScope;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.PackageEndpointCheck;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.TokenCreator;
import io.floci.aws.services.iam.model.SessionCredential;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The checks a package manager's requests to a repository's endpoint pass under IAM enforcement. A request carries a
 * token GetAuthorizationToken issued rather than a signature, and the token stands for the caller it was issued to
 * ({@link TokenCreator}): each request is decided on that caller's current policies beside the repository's and the
 * domain's own, for the actions the generated IAM table names, each on the resource of the type it names, its ARN
 * filled in from the request ({@link RequestResources#namedArn}). A read needs what the CodeArtifact user guide's
 * permissions reference says, "codeartifact:ReadFromRepository Required to read from a repository using a package
 * manager client", on the repository ({@link IamAuthorizedActions#packageEndpointReads}). A publish needs what its
 * page on repository policies says, "The codeartifact:PublishPackageVersion action is used to control permission to
 * publish new versions of a package. The resource used with this action must be a package.", and for some formats
 * more beside it, "NuGet: codeartifact:ReadFromRepository and specify the repository resource" and "Maven:
 * codeartifact:PutPackageMetadata" ({@link IamAuthorizedActions#packageEndpointPublishes}). Adding or removing an npm
 * tag needs what the reference says, "codeartifact:PutPackageMetadata Required to ... add or remove npm tags from npm
 * package versions" ({@link IamAuthorizedActions#packageEndpointTagChanges}). A caller allowed the token but not the
 * request is refused, and a caller whose policies have since been changed to deny it, or who has been deleted, is
 * refused the token's next use: "If you used long-term IAM user credentials to create the access token, you must
 * modify the user's policy to deny access, or delete the IAM user". Nothing is checked with IAM enforcement off.
 */
@ApplicationScoped
public class CodeArtifactPackageAuthorizer {

    private static final String NAMESPACE = "codeartifact";

    /**
     * A package a publish or a tag change names: its namespace, null for a package with none, and its name as the
     * request spells it.
     */
    public record PackageName(String namespace, String name) {
    }

    private final IamEnforcementFilter iamEnforcement;
    private final RoleResourceAccessAuthorizer access;
    private final IamConditionContextResolver conditionContext;
    private final RegionResolver regionResolver;
    private final CurrentVertxRequest currentVertxRequest;

    @Inject
    public CodeArtifactPackageAuthorizer(IamEnforcementFilter iamEnforcement, RoleResourceAccessAuthorizer access,
                                         IamConditionContextResolver conditionContext, RegionResolver regionResolver,
                                         CurrentVertxRequest currentVertxRequest) {
        this.iamEnforcement = iamEnforcement;
        this.access = access;
        this.conditionContext = conditionContext;
        this.regionResolver = regionResolver;
        this.currentVertxRequest = currentVertxRequest;
    }

    /** Whether a package manager's requests are checked at all, which they are only under IAM enforcement. */
    public boolean checksPackageRequests() {
        return iamEnforcement.enforces();
    }

    /**
     * Who signed a token request: {@code creator}, the caller the token stands for, null with IAM enforcement off,
     * where its uses are not checked; and {@code roleSessionExpiration}, when the credentials of the role session that
     * signed it expire, with enforcement on or off, null for any other credential. The user guide: "If login or
     * get-authorization-token is called while assuming a role, you can configure the lifetime of the token to be equal
     * to the remaining time in the session duration of the role by setting the value of --duration-seconds to 0."
     */
    public record TokenSigner(TokenCreator creator, Instant roleSessionExpiration) {
    }

    /**
     * The {@link TokenSigner} of a request signed with {@code authorization}, its caller read once.
     * {@code authorization} is the request's credential as {@link IamEnforcementFilter#requestAuthorization} gives it,
     * whether the header or the query string signed it.
     */
    public TokenSigner tokenSigner(String authorization) {
        Optional<TokenCreator> signed = iamEnforcement.signedCaller(authorization);
        return new TokenSigner(iamEnforcement.enforces() ? signed.orElse(null) : null,
                signed.map(TokenCreator::session).filter(CodeArtifactPackageAuthorizer::isRoleSession)
                        .map(SessionCredential::getExpiration).orElse(null));
    }

    /**
     * Whether {@code session} is a role's, its ARN naming an IAM role. A federated user's session holds its
     * {@code federated-user} ARN there instead, and a session of a user's own keys none.
     */
    private static boolean isRoleSession(SessionCredential session) {
        String arn = session.getRoleArn();
        return AwsArnUtils.isArn(arn) && AwsArnShapes.isIamRole(AwsArnUtils.parse(arn));
    }

    /**
     * Refuses a read of {@code repository} of {@code domain} through its endpoint that {@link #readRefusal} refuses, as
     * a package manager is refused what its token's caller is not allowed: 403 Forbidden, with the access denied
     * message as its body. A token that is no live one for the domain stays 401, before this.
     */
    public void requireRead(AuthorizationTokenScope scope, String domain, String repository) {
        readRefusal(scope, domain, repository, RequestConnection.ofCurrent(currentVertxRequest))
                .ifPresent(CodeArtifactPackageAuthorizer::refuse);
    }

    /**
     * Refuses a publish of a package version of {@code format} through the endpoint of {@code repository} of
     * {@code domain} that {@link #publishRefusal} refuses, as {@link #requireRead} refuses a read.
     */
    public void requirePublish(AuthorizationTokenScope scope, String domain, String repository, String format,
                               PackageName published) {
        requirePublish(scope, domain, repository, format, published == null ? List.of() : List.of(published));
    }

    /**
     * Refuses a publish whose path reads as each of {@code readings}, one file the layout alone cannot place in one
     * package, unless the caller may publish under one of them: the caller of any package that owns the path may
     * write it. Refused with the first reading's refusal, and refused for no reading at all.
     */
    public void requirePublish(AuthorizationTokenScope scope, String domain, String repository, String format,
                               List<PackageName> readings) {
        RequestConnection connection = RequestConnection.ofCurrent(currentVertxRequest);
        Optional<String> first = Optional.empty();
        for (PackageName reading : readings) {
            Optional<String> refused = publishRefusal(scope, domain, repository, format, reading, connection);
            if (refused.isEmpty()) {
                return;
            }
            first = first.or(() -> refused);
        }
        (readings.isEmpty() ? publishRefusal(scope, domain, repository, format, null, connection) : first)
                .ifPresent(CodeArtifactPackageAuthorizer::refuse);
    }

    /**
     * Why the token {@code scope} stands for may not read from {@code repository} of {@code domain} through its
     * endpoint, as the message an access denied answer carries, or nothing when it may. The repository is named by its
     * ARN in the token's account and Region whether or not it exists, as the check comes before CodeArtifact looks for
     * it. The read's {@code connection} gives the decision its address and transport keys
     * ({@link IamConditionContextResolver#putConnectionKeys}).
     */
    public Optional<String> readRefusal(AuthorizationTokenScope scope, String domain, String repository,
                                        RequestConnection connection) {
        return refusal(scope, "reads", IamAuthorizedActions.packageEndpointReads(NAMESPACE),
                repositoryNames(domain, repository), connection);
    }

    /**
     * Why the token {@code scope} stands for may not publish a version of {@code published}, a package of
     * {@code format}, through the endpoint of {@code repository} of {@code domain}, or nothing when it may, as
     * {@link #readRefusal} says of a read: the package is named by its ARN with its namespace empty where it has none
     * and its name as CodeArtifact normalizes it. A publish whose request names no package ({@code published} null)
     * is refused, as nothing could allow it.
     */
    public Optional<String> publishRefusal(AuthorizationTokenScope scope, String domain, String repository,
                                           String format, PackageName published, RequestConnection connection) {
        return refusal(scope, "publishes", IamAuthorizedActions.packageEndpointPublishes(NAMESPACE, format),
                packageNames(domain, repository, format, published), connection);
    }

    /**
     * Why the token {@code scope} stands for may not add or remove a tag of {@code tagged}, a package of
     * {@code format}, through the endpoint of {@code repository} of {@code domain}, or nothing when it may, as
     * {@link #publishRefusal} says of a publish, one naming no package refused too.
     */
    public Optional<String> tagChangeRefusal(AuthorizationTokenScope scope, String domain, String repository,
                                             String format, PackageName tagged, RequestConnection connection) {
        return refusal(scope, "tag changes", IamAuthorizedActions.packageEndpointTagChanges(NAMESPACE, format),
                packageNames(domain, repository, format, tagged), connection);
    }

    /**
     * Why the token {@code scope} stands for is refused one of a package manager's {@code requests}, checked for each
     * of {@code checks} on the resource of its type whose ARN {@code names} fills in, or nothing when it is allowed
     * every one. A token naming no caller is refused, as are requests the generated table names no action for or
     * checks on a type the request names no resource of.
     */
    private Optional<String> refusal(AuthorizationTokenScope scope, String requests, List<PackageEndpointCheck> checks,
                                     Map<String, String> names, RequestConnection connection) {
        if (!iamEnforcement.enforces()) {
            return Optional.empty();
        }
        TokenCreator creator = scope.creator();
        if (creator == null) {
            return Optional.of("The authorization token names no caller IAM knows.");
        }
        if (checks.isEmpty()) {
            return Optional.of("The generated IAM tables name no action a package manager's " + requests
                    + " are checked for.");
        }
        String partition = regionResolver.partitionForRegion(scope.region());
        for (PackageEndpointCheck check : checks) {
            Optional<String> resource = RequestResources.namedArn(NAMESPACE, check.resourceType(), names, partition,
                    scope.region(), scope.owner());
            if (resource.isEmpty()) {
                return Optional.of("The generated IAM tables check a package manager's " + requests + " on a "
                        + check.resourceType() + ", which the request names none of.");
            }
            Map<String, List<String>> context = new LinkedHashMap<>(conditionContext.withResourceContext(Map.of(),
                    check.action(), resource.get()));
            IamConditionContextResolver.putConnectionKeys(context, connection);
            Optional<String> refused = access.creatorRefusal(creator, check.action(), resource.get(), scope.region(),
                    context);
            if (refused.isPresent()) {
                return refused;
            }
        }
        return Optional.empty();
    }

    /** The values a repository's ARN format takes, by the Service Reference's names of its variables. */
    private static Map<String, String> repositoryNames(String domain, String repository) {
        return Map.of("DomainName", domain, "RepositoryName", repository);
    }

    /**
     * The values a package's ARN format takes beside its repository's: the empty string for a package with no
     * namespace ("The ARN for an npm package without a scope has the empty string for the namespace field"), and its
     * name as CodeArtifact stores it and writes it in ARNs. Only the repository's for no package, so no package's ARN
     * is filled in and the request is refused.
     */
    private static Map<String, String> packageNames(String domain, String repository, String format,
                                                    PackageName named) {
        Map<String, String> names = new LinkedHashMap<>(repositoryNames(domain, repository));
        if (named == null) {
            return names;
        }
        names.put("PackageFormat", format);
        names.put("PackageNamespace", named.namespace() == null ? "" : named.namespace());
        names.put("PackageName", CodeArtifactService.normalizedPackageName(format, named.name()));
        return names;
    }

    /** Refuses a request as a package manager is refused what its token's caller is not allowed. */
    private static void refuse(String message) {
        throw new ForbiddenException(Response.status(Response.Status.FORBIDDEN).type(MediaType.TEXT_PLAIN)
                .entity(message).build());
    }
}
