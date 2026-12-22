package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.auth.BearerTokens;
import io.floci.aws.core.common.auth.BedrockApiKeys;
import io.floci.aws.core.common.auth.SigV4aSignature;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.s3.PreSignedUrlFilter;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

import java.util.Optional;
import java.util.Set;

/**
 * Populates {@link RequestContext} with the account ID and region derived from
 * the incoming AWS Authorization header or, for presigned URL requests, the
 * X-Amz-Credential query parameter. Runs at AUTHENTICATION priority so that
 * downstream filters (e.g. IAM enforcement) can rely on the context being set.
 *
 * <p>Account resolution precedence: a 12-digit access key ID is used directly as
 * the account; otherwise IAM and temporary credentials (e.g. assumed-role {@code ASIA...}
 * keys) are looked up via {@link SessionAccountLookup}; if
 * neither matches, the configured default account applies.
 *
 * <p>An Amazon Bedrock API key sent as a bearer token on a route of a service that takes them is read as the
 * credential it stands for ({@link BedrockApiKeys}): a short-term key as the presigned credential it carries, a
 * long-term one as its IAM user's, in the account holding it. The key is left on the request for
 * {@link IamEnforcementFilter} under {@link BedrockApiKeys#PROPERTY}.
 *
 * <p>A request whose credentials resolve to a closed account (see {@link ClosedAccountLookup}) is refused.
 */
@Provider
@ApplicationScoped
@Priority(Priorities.AUTHENTICATION - 100)
public class AccountContextFilter implements ContainerRequestFilter {

    /**
     * Set by a {@code @PreMatching} Host filter that resolved the request to a resource owned by
     * one account (a Cognito custom domain). Such requests carry no AWS credential, so the
     * owner's account is used instead of the default one. A request pinned to a closed account is refused, as one
     * its credentials sign is.
     */
    public static final String PINNED_ACCOUNT_PROPERTY = AccountContextFilter.class.getName() + ".accountId";

    /**
     * Set beside {@link #PINNED_ACCOUNT_PROPERTY} by a filter that resolved the request to a Region as well (a token
     * that acts in one), which the request then runs in instead of the default Region.
     */
    public static final String PINNED_REGION_PROPERTY = AccountContextFilter.class.getName() + ".region";

    private static final Logger LOG = Logger.getLogger(AccountContextFilter.class);

    /** The signing names S3 answers to; an S3 client expects S3's XML error document. */
    private static final Set<String> S3_SIGNING_NAMES = Set.of("s3", "s3express");

    @Context
    ResourceInfo resourceInfo;

    private final AccountResolver accountResolver;
    private final RegionResolver regionResolver;
    private final RequestContext requestContext;
    private final SessionAccountLookup sessionAccountLookup;
    // Read lazily, as IamService reads the organization ports: absent when Organizations is not deployed.
    private final Instance<ClosedAccountLookup> closedAccountLookup;
    // Lazily resolved: JAX-RS providers are instantiated before runtime config mappings exist
    // (the AwsProtocolClaimFilter pattern). jakarta.inject.Provider is qualified inline because
    // this class also carries the JAX-RS @Provider annotation.
    private final MemoizedSupplier<EmulatorConfig> config;
    private final MemoizedSupplier<ResolvedServiceCatalog> catalog;
    private final MemoizedSupplier<BedrockApiKeys> apiKeys;

    @Inject
    public AccountContextFilter(AccountResolver accountResolver,
                                RegionResolver regionResolver,
                                RequestContext requestContext,
                                SessionAccountLookup sessionAccountLookup,
                                Instance<ClosedAccountLookup> closedAccountLookup,
                                jakarta.inject.Provider<EmulatorConfig> configProvider,
                                jakarta.inject.Provider<ResolvedServiceCatalog> catalogProvider,
                                jakarta.inject.Provider<BedrockApiKeys> apiKeysProvider) {
        this.accountResolver = accountResolver;
        this.regionResolver = regionResolver;
        this.requestContext = requestContext;
        this.sessionAccountLookup = sessionAccountLookup;
        this.closedAccountLookup = closedAccountLookup;
        this.config = new MemoizedSupplier<>(configProvider::get);
        this.catalog = new MemoizedSupplier<>(catalogProvider::get);
        this.apiKeys = new MemoizedSupplier<>(apiKeysProvider::get);
    }

    private EmulatorConfig config() {
        return config.get();
    }

    private ResolvedServiceCatalog catalog() {
        return catalog.get();
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        requestContext.setApiRequest(true);
        Object pinnedAccount = ctx.getProperty(PINNED_ACCOUNT_PROPERTY);
        if (pinnedAccount != null) {
            requestContext.setAccountId(pinnedAccount.toString());
            requestContext.setAccessKeyId(null);
            requestContext.setSessionToken(null);
            Object pinnedRegion = ctx.getProperty(PINNED_REGION_PROPERTY);
            applyRegion(pinnedRegion != null ? pinnedRegion.toString() : regionResolver.resolveRegionFromAuth(null));
            // A closed account serves nothing, whatever resolved the request to it.
            if (accountClosed()) {
                rejectClosedAccount(ctx, null);
            }
            return;
        }
        MultivaluedMap<String, String> query = ResteasyRequests.queryParameters(ctx);
        String sessionToken = extractSessionToken(ctx, query);
        String auth = ctx.getHeaderString("Authorization");
        if (rejectAmbiguousRegion(ctx, auth, query)) {
            return;
        }
        boolean legacyS3Authorization = resourceInfo != null
                && catalog().byResourceClass(resourceInfo.getResourceClass())
                        .map(ServiceDescriptor::acceptsLegacyAuthorization).orElse(false)
                && !config().services().iam().enforcementEnabled();
        String akid = legacyS3Authorization
                ? accountResolver.extractS3AccessKeyId(auth) : accountResolver.extractAccessKeyId(auth);
        if (akid != null) {
            requestContext.setAccountId(resolveAccount(akid, accountResolver.resolve(auth)));
            requestContext.setAccessKeyId(akid);
            requestContext.setSessionToken(sessionToken);
            // A SigV4A scope has no region segment; the regions come from the signed region set.
            boolean sigV4a = auth.trim().startsWith(SigV4aSignature.ALGORITHM + " ");
            String region = sigV4a
                    ? regionResolver.resolveRegionFromRegionSet(ctx.getHeaderString("X-Amz-Region-Set"))
                    : regionResolver.resolveRegionFromAuth(auth);
            applyRegion(region);
            // Only a refusal or strict mode needs the signing name, so it is parsed only then.
            if (!servesRegion(region)) {
                rejectUnknownRegion(ctx, region, SigV4CredentialScope.serviceName(auth));
                return;
            }
            if (accountClosed()) {
                // A SigV2 header names no service, and only S3 accepts one.
                rejectClosedAccount(ctx, SigV4CredentialScope.serviceName(auth)
                        .orElse(legacyS3Authorization ? "s3" : null));
                return;
            }
            if (config().partitions().strict()) {
                rejectPartitionAbsentService(ctx, SigV4CredentialScope.serviceName(auth).orElse(null));
            }
        } else {
            // A present Authorization header wins, as in IamEnforcementFilter: an unrecognised one
            // must not let the query string pick an account that IAM then never checks.
            boolean hasAuthHeader = auth != null && !auth.isBlank();
            Optional<BedrockApiKeys.ApiKey> apiKey = BearerTokens.isBearerToken(auth) && takesApiKeys()
                    ? apiKeys.get().resolve(auth) : Optional.empty();
            if (apiKey.isPresent()) {
                routeApiKey(ctx, apiKey.get());
                return;
            }
            String credential = hasAuthHeader
                    ? null : query.getFirst("X-Amz-Credential");
            if (credential != null && !credential.isEmpty()
                    && query.containsKey("X-Amz-Algorithm")) {
                String presignedAkid = accountResolver.extractPresignedAccessKeyId(credential);
                requestContext.setAccountId(
                        resolveAccount(presignedAkid, accountResolver.resolveFromPresignedCredential(credential)));
                requestContext.setAccessKeyId(presignedAkid);
                requestContext.setSessionToken(sessionToken);
                boolean sigV4a = SigV4aSignature.ALGORITHM.equals(
                        query.getFirst("X-Amz-Algorithm"));
                String region = sigV4a
                        ? regionResolver.resolveRegionFromRegionSet(
                                query.getFirst("X-Amz-Region-Set"))
                        : regionResolver.resolveRegionFromPresignedCredential(credential);
                applyRegion(region);
                if (!servesRegion(region)) {
                    rejectUnknownRegion(ctx, region, SigV4CredentialScope.serviceNameFromCredential(credential));
                    return;
                }
                if (accountClosed()) {
                    rejectClosedAccount(ctx, SigV4CredentialScope.serviceNameFromCredential(credential).orElse(null));
                    return;
                }
                if (config().partitions().strict()) {
                    rejectPartitionAbsentService(ctx,
                            SigV4CredentialScope.serviceNameFromCredential(credential).orElse(null));
                }
            } else {
                requestContext.setAccountId(accountResolver.resolve(null));
                requestContext.setAccessKeyId(null);
                requestContext.setSessionToken(null);
                applyRegion(regionResolver.resolveRegionFromAuth(null));
            }
        }
    }

    /**
     * Whether the matched route belongs to a service whose routes take an Amazon Bedrock API key: one read under a
     * namespace the generated table gives a bearer token's action for ({@link IamAuthorizedActions#bearerToken}).
     */
    private boolean takesApiKeys() {
        return resourceInfo != null && resourceInfo.getResourceClass() != null
                && catalog().byResourceClass(resourceInfo.getResourceClass())
                        .map(descriptor -> descriptor.routeScopes().stream()
                                .map(catalog()::canonicalCredentialScope)
                                .anyMatch(scope -> IamAuthorizedActions.bearerToken(scope).isPresent()))
                        .orElse(false);
    }

    /**
     * Routes a request by the API key it carries: a short-term key as the presigned request it is, in the account of
     * the key that signed it and the Region its credential scope names, which is the only one it works in; a
     * long-term key in the account holding it and the Region its endpoint's host names, the default Region for a host
     * naming none, as {@code localhost} does.
     */
    private void routeApiKey(ContainerRequestContext ctx, BedrockApiKeys.ApiKey key) {
        ctx.setProperty(BedrockApiKeys.PROPERTY, key);
        String region;
        if (key.shortTerm()) {
            requestContext.setAccountId(resolveAccount(key.accessKeyId(),
                    accountResolver.resolveFromPresignedCredential(key.credential())));
            region = regionResolver.resolveRegionFromPresignedCredential(key.credential());
        } else {
            requestContext.setAccountId(key.keyAccountId());
            String hostRegion = regionResolver.resolveRegionFromServiceHost(RequestHost.of(ctx));
            region = hostRegion != null ? hostRegion : regionResolver.resolveRegionFromAuth(null);
        }
        requestContext.setAccessKeyId(key.accessKeyId());
        requestContext.setSessionToken(key.sessionToken());
        applyRegion(region);
        if (!servesRegion(region)) {
            rejectUnknownRegion(ctx, region, Optional.of(BedrockApiKeys.SIGNING_NAME));
            return;
        }
        if (accountClosed()) {
            rejectClosedAccount(ctx, BedrockApiKeys.SIGNING_NAME);
            return;
        }
        if (config().partitions().strict()) {
            rejectPartitionAbsentService(ctx, BedrockApiKeys.SIGNING_NAME);
        }
    }

    private String extractSessionToken(ContainerRequestContext ctx, MultivaluedMap<String, String> query) {
        String token = ctx.getHeaderString("X-Amz-Security-Token");
        if (token != null && !token.isBlank()) {
            return token.trim();
        }
        token = query.getFirst("X-Amz-Security-Token");
        if (token != null && !token.isBlank()) {
            return token.trim();
        }
        return null;
    }

    /**
     * The region and its partition travel together: the SigV4 credential scope is the only
     * place a request says which partition it belongs to (a China client signs {@code cn-north-1}
     * even for IAM), so the partition is derived here, once, from the same value.
     */
    private void applyRegion(String region) {
        requestContext.applyRegion(region, regionResolver);
    }

    /** Refuses delimiters in region interpretations used by request context or downstream dispatch. */
    private boolean rejectAmbiguousRegion(ContainerRequestContext ctx, String authorization,
                                          MultivaluedMap<String, String> query) {
        String queryCredential = authorization == null || authorization.isBlank()
                ? query.getFirst("X-Amz-Credential") : null;
        String parsedAuthorization = queryCredential == null ? authorization
                : IamEnforcementFilter.requestAuthorization(null, query);
        // Some Query routes synthesize this header even without X-Amz-Algorithm. Inspect the
        // same region they use, in addition to the split credential used by request context.
        // The region is part of this text or a published one, so text without ':' cannot name an ambiguous one.
        String region = parsedAuthorization == null || parsedAuthorization.indexOf(':') < 0
                ? null : regionResolver.resolveRegionFromAuthOrNull(parsedAuthorization);
        if (!RegionResolver.containsArnDelimiter(region) && queryCredential != null) {
            region = regionResolver.resolveRegionFromPresignedCredential(queryCredential);
        }
        if (!RegionResolver.containsArnDelimiter(region)) {
            return false;
        }
        applyRegion(region);
        rejectUnknownRegion(ctx, region, SigV4CredentialScope.serviceName(parsedAuthorization));
        return true;
    }

    private boolean servesRegion(String region) {
        return !RegionResolver.containsArnDelimiter(region)
                && (RegionResolver.isKnownRegion(region) || config().partitions().allowUnknownRegions());
    }

    /**
     * A scope region no partition publishes or admits by its region pattern is refused, as moto
     * and LocalStack refuse it by default: on AWS such a label never resolves a host, and served
     * here it would mint ARNs and a storage namespace for a region that does not exist. The
     * region and partition stay on the request context so the error mappers see them. S3
     * clients get S3's own XML {@code AuthorizationHeaderMalformed} (the wording S3 and minio use
     * for a wrong scope region). Everyone else gets {@code InvalidSignatureException}, as a Query
     * {@code <ErrorResponse>} for a claimed Query or form-encoded request, CBOR for a claimed
     * CBOR request, and JSON otherwise. The pre-matching protocol claim is already available.
     */
    private void rejectUnknownRegion(ContainerRequestContext ctx, String region, Optional<String> signingName) {
        boolean ambiguous = RegionResolver.containsArnDelimiter(region);
        LOG.debugv("Refusing request signed for unknown region {0} (service {1}): {2} {3}",
                region, signingName.orElse("?"), ctx.getMethod(), ctx.getUriInfo().getPath());
        if (signingName.isPresent() && S3_SIGNING_NAMES.contains(signingName.get())) {
            ctx.abortWith(PreSignedUrlFilter.errorResponse(400, "AuthorizationHeaderMalformed",
                    ambiguous ? "The authorization header is malformed; the region '" + region
                            + "' must not contain ':'."
                            : "The authorization header is malformed; the region '" + region
                            + "' is wrong; expecting a region AWS publishes."));
            return;
        }
        String message = ambiguous ? "Region '" + region + "' must not contain ':' because it separates ARN fields."
                : "Region '" + region + "' is not a region in any AWS partition. Sign the request "
                + "for a published region, or set floci.partitions.allow-unknown-regions=true.";
        WireProtocol protocol = ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim
                ? claim.protocol() : WireProtocol.REST;
        if (protocol == WireProtocol.RPCV2_CBOR || protocol == WireProtocol.AWS_CBOR_TARGET) {
            String contentType = ctx.getHeaderString(AwsCborContentTypeFilter.ORIGINAL_CONTENT_TYPE_HEADER);
            if (contentType == null) {
                contentType = ctx.getHeaderString("Content-Type");
            }
            ctx.abortWith(CborErrorResponses.of(new AwsException("InvalidSignatureException", message, 400),
                    CborErrorResponses.mediaTypeFor(contentType), ProtocolClaim.serviceOf(ctx)));
            return;
        }
        if (protocol == WireProtocol.AWS_QUERY || isFormEncoded(ResteasyRequests.mediaType(ctx))) {
            ctx.abortWith(AwsQueryResponse.error("InvalidSignatureException", message, null, 400));
            return;
        }
        ctx.abortWith(AwsProtocolClaimFilter.errorResponse(400, "InvalidSignatureException", message));
    }

    private boolean accountClosed() {
        return closedAccountLookup.isResolvable() && closedAccountLookup.get().isClosed(requestContext.getAccountId());
    }

    /**
     * A closed account's credentials and sessions stop working on AWS, so its requests are refused here, before
     * signature checks and whether or not IAM enforcement is on. AWS documents only that the calls fail, not an
     * error code, so the refusal is the one IAM enforcement gives a credential it does not recognize.
     */
    private void rejectClosedAccount(ContainerRequestContext ctx, String signingName) {
        LOG.debugv("Refusing request from closed account {0}: {1} {2}",
                requestContext.getAccountId(), ctx.getMethod(), ctx.getUriInfo().getPath());
        String credentialScope = null;
        if (signingName != null) {
            // S3 answers in its own vocabulary whichever of its signing names the request carries, though s3express
            // is an IAM namespace of its own.
            credentialScope = S3_SIGNING_NAMES.contains(signingName) ? "s3"
                    : catalog().canonicalCredentialScope(signingName);
        }
        ctx.abortWith(IamEnforcementFilter.unrecognizedClientResponse(credentialScope, ctx));
    }

    private static boolean isFormEncoded(MediaType mediaType) {
        return mediaType != null
                && "application".equalsIgnoreCase(mediaType.getType())
                && "x-www-form-urlencoded".equalsIgnoreCase(mediaType.getSubtype());
    }

    /**
     * Strict partition mode. AWS publishes no endpoint for a service outside the partitions it
     * exists in (CloudFront in GovCloud, Lightsail in China); a client there never reaches
     * an API because the host does not resolve, which the SDKs surface as an
     * {@code UnknownHostException}. Floci cannot fail DNS, so it answers the request with the
     * same 404 shape the unknown-service-scope guard uses. Only a service the published data
     * lists in some other partition is refused: {@code endpoints.json} omits the newer services
     * entirely, and silence there is not absence. Off by default: Floci serves every enabled
     * service in every partition.
     */
    private void rejectPartitionAbsentService(ContainerRequestContext ctx, String signingName) {
        if (signingName == null) {
            return;
        }
        Optional<AwsPartition> partition = AwsPartitions.find(requestContext.getPartition());
        if (partition.isEmpty() || !AwsPartitions.publishesSomewhere(signingName)
                || partition.get().offersSigningName(signingName)) {
            return;
        }
        String partitionId = partition.get().id();
        LOG.infov("Rejecting request signed for {0} in partition {1}, which publishes no endpoint for it: {2} {3}",
                signingName, partitionId, ctx.getMethod(), ctx.getUriInfo().getPath());
        String message = "Service " + signingName + " has no endpoint in partition " + partitionId
                + ": on AWS the host does not resolve there (the SDKs report an UnknownHostException). "
                + "Floci is running with floci.partitions.strict=true.";
        if (isFormEncoded(ResteasyRequests.mediaType(ctx))) {
            ctx.abortWith(AwsQueryResponse.error("UnknownOperationException", message, null, 404));
            return;
        }
        ctx.abortWith(AwsProtocolClaimFilter.unknownOperationResponse(404, message));
    }

    /**
     * Applies account resolution to header and presigned credentials, including legacy S3 keys.
     */
    private String resolveAccount(String akid, String resolvedDefault) {
        if (akid != null) {
            if (AccountResolver.isAccountId(akid)) {
                return akid;
            }
            Optional<String> credentialAccount = sessionAccountLookup.resolveAccountId(akid)
                    .or(() -> sessionAccountLookup.purgedAccountOf(akid));
            if (credentialAccount.isPresent()) {
                return credentialAccount.get();
            }
        }
        return resolvedDefault;
    }
}
