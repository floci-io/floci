package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.auth.SigV4aSignature;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves the region, account and partition a request runs under, and mints ARNs for them.
 *
 * <p>The deployment's partition is derived from {@code floci.default-region} unless
 * {@code floci.partitions.id} names it explicitly ({@link PartitionStartupValidator} checks the
 * two agree). Each request's partition comes from its SigV4 signing region: a request signed
 * with {@code cn-north-1} belongs to {@code aws-cn} whatever the deployment default, so one
 * process can serve several partitions. Requests with no credential, and work outside a request
 * scope (pollers, startup), get the deployment's partition.
 */
@ApplicationScoped
public class RegionResolver {

    // Matches: Credential=AKID/20260215/us-west-2/s3/aws4_request
    private static final Pattern CREDENTIAL_REGION_PATTERN =
            Pattern.compile("Credential=\\S+/\\d{8}/([^/]+)/");

    // Matches ONLY a real AWS region label immediately after ".execute-api.", e.g.
    //   abc123.execute-api.ap-northeast-2.localhost:4566 -> "ap-northeast-2"
    //   abc123.execute-api.us-east-1.amazonaws.com        -> "us-east-1"
    // A region id is {geo}-{direction(s)}-{number} (us-east-1, ap-northeast-2, us-gov-east-1,
    // eusc-de-east-1), and the label is then checked against the published region ids.
    // This deliberately does NOT match Floci's built-in execute-api DNS suffixes
    // (…execute-api.localhost, …execute-api.localhost.floci.io, …execute-api.localhost.localstack.cloud):
    // those carry no region label, so the older `[a-zA-Z0-9-]+` pattern mis-parsed "localhost"
    // as the region and broke the region-scoped API lookup. Case-insensitive per DNS.
    private static final Pattern HOST_REGION_PATTERN =
            Pattern.compile("\\.execute-api\\.([a-z]{2,4}-[a-z-]+-\\d+)\\.", Pattern.CASE_INSENSITIVE);

    private final String defaultRegion;
    private final String defaultAccountId;
    private final String defaultPartition;

    // Field-injected so the two-arg constructor used in tests remains valid.
    @Inject
    Instance<RequestContext> requestContextInstance;

    private final MemoizedSupplier<RequestContext> requestContextProxy =
            new MemoizedSupplier<>(() -> requestContextInstance.get());

    @Inject
    public RegionResolver(EmulatorConfig config) {
        this(config.defaultRegion(), config.defaultAccountId(),
                effectivePartition(config.defaultRegion(), config.partitions().id()));
    }

    /** Derives the deployment partition from the default region. */
    public RegionResolver(String defaultRegion, String defaultAccountId) {
        this(defaultRegion, defaultAccountId, AwsRegions.partitionFor(defaultRegion));
    }

    public RegionResolver(String defaultRegion, String defaultAccountId, String defaultPartition) {
        this.defaultRegion = defaultRegion;
        this.defaultAccountId = defaultAccountId;
        this.defaultPartition = defaultPartition;
    }

    /**
     * The partition a deployment serves: {@code floci.partitions.id} when set, otherwise the
     * partition of {@code floci.default-region} (fail-open to {@code aws} for a region the
     * vendored data does not know, which {@link PartitionStartupValidator} warns about).
     */
    public static String effectivePartition(String defaultRegion, Optional<String> configuredPartition) {
        return configuredPartition
                .map(String::trim)
                .filter(id -> !id.isEmpty())
                .map(id -> id.toLowerCase(Locale.ROOT))
                .orElseGet(() -> AwsRegions.partitionFor(defaultRegion));
    }

    /**
     * The Region a request's {@code Authorization} header names: its SigV4 credential scope's, or its SigV4a region
     * set's. A header carrying a credential of another kind names none, so the request is served in the Region the
     * filter that read that credential gave it ({@link #getRegion}): an Amazon Bedrock API key's, for one (see
     * {@link AccountContextFilter}), which works only in the Region it was generated in.
     */
    public String resolveRegion(HttpHeaders headers) {
        if (headers == null) {
            return defaultRegion;
        }
        String authorization = headers.getHeaderString("Authorization");
        if (authorization != null
                && authorization.trim().startsWith(SigV4aSignature.ALGORITHM + " ")) {
            return resolveRegionFromRegionSet(headers.getHeaderString("X-Amz-Region-Set"));
        }
        if (authorization != null && !authorization.isBlank() && !SigV4CredentialScope.hasCredential(authorization)) {
            return getRegion();
        }
        return resolveRegionFromAuth(authorization);
    }

    /**
     * The region label the SigV4 credential scope names, unvalidated: {@code AccountContextFilter}
     * decides whether an unknown label is served or refused (see {@link #isKnownRegion}), and
     * needs the raw label either way so the rejection can name it. A {@code <partition>-global}
     * pseudo-region is the one exception, see {@link #withoutPseudoRegion}.
     */
    public String resolveRegionFromAuth(String authorizationHeader) {
        if (authorizationHeader == null || authorizationHeader.isEmpty()) {
            return defaultRegion;
        }
        if (!SigV4CredentialScope.hasCredential(authorizationHeader)) {
            return defaultRegion;
        }
        String region = SigV4CredentialScope.segment(authorizationHeader, SigV4CredentialScope.Segment.THIRD);
        if (region != null) {
            return withoutPseudoRegion(region);
        }
        Matcher matcher = CREDENTIAL_REGION_PATTERN.matcher(authorizationHeader);
        return matcher.find() ? withoutPseudoRegion(matcher.group(1)) : defaultRegion;
    }

    /**
     * A {@code <partition>-global} pseudo-region named as a signing region becomes that
     * partition's implicit global region ({@code aws-cn-global} is served as
     * {@code cn-northwest-1}). AWS never signs with a pseudo-region: botocore's
     * {@code endpoints.json} maps each to a real {@code credentialScope} region, so serving the
     * label as-is would give a hand-rolled client a storage namespace and ARNs
     * ({@code arn:aws-cn:sqs:aws-cn-global:...}) for a region that does not exist. Every other
     * label, an unknown one included, is returned untouched.
     */
    static String withoutPseudoRegion(String label) {
        if (label == null) {
            return null;
        }
        String normalized = AwsPartitions.normalizeRegion(label);
        return normalized.equals(label.trim().toLowerCase(Locale.ROOT)) ? label : normalized;
    }

    /**
     * True when some partition publishes {@code region} or its region pattern admits it, which
     * is the AWS SDKs' own rule: a region launched after the vendored data was refreshed still
     * resolves by pattern. A {@code <partition>-global} pseudo-region counts. Null and blank do
     * not.
     */
    public static boolean isKnownRegion(String region) {
        return AwsPartitions.forRegion(region).isPresent();
    }

    /** A colon separates ARN fields and cannot be part of a request's region label. */
    public static boolean containsArnDelimiter(String region) {
        return region != null && region.indexOf(':') >= 0;
    }

    /**
     * Resolves the region from an X-Amz-Credential value found in
     * presigned URL query parameters.
     * Format: accessKeyID/date/region/service/aws4_request
     * Falls back to the configured default region if the credential value
     * is null, empty, or does not contain enough segments.
     */
    public String resolveRegionFromPresignedCredential(String credentialValue) {
        if (credentialValue == null || credentialValue.isEmpty()) {
            return defaultRegion;
        }
        String[] parts = credentialValue.split("/");
        if (parts.length >= 3) {
            return withoutPseudoRegion(parts[2]);
        }
        return defaultRegion;
    }


    /**
     * The region a SigV4A ({@code AWS4-ECDSA-P256-SHA256}) request is served in. Its credential
     * scope names no region; the signed {@code X-Amz-Region-Set} lists the ones the signature is
     * good for. A set of exactly one concrete region selects it. A wildcard, a list, or no set
     * leaves the choice to the server, which serves the default region.
     */
    public String resolveRegionFromRegionSet(String regionSet) {
        if (regionSet == null || regionSet.isBlank()) {
            return defaultRegion;
        }
        String[] regions = regionSet.split(",", -1);
        if (regions.length != 1) {
            return defaultRegion;
        }
        String only = regions[0].trim();
        if (only.isEmpty() || only.contains("*")) {
            return defaultRegion;
        }
        return withoutPseudoRegion(only);
    }

    /**
     * Resolves the region from a SigV4 Authorization credential scope, or
     * null when the header is absent or carries no parseable credential —
     * for callers that treat an unresolved region differently from the
     * default region.
     */
    public String resolveRegionFromAuthOrNull(String authorizationHeader) {
        if (authorizationHeader == null || authorizationHeader.isEmpty()) {
            return null;
        }
        if (!SigV4CredentialScope.hasCredential(authorizationHeader)) {
            return null;
        }
        String region = SigV4CredentialScope.segment(authorizationHeader, SigV4CredentialScope.Segment.THIRD);
        if (region != null) {
            return withoutPseudoRegion(region);
        }
        Matcher matcher = CREDENTIAL_REGION_PATTERN.matcher(authorizationHeader);
        return matcher.find() ? withoutPseudoRegion(matcher.group(1)) : null;
    }

    /**
     * Resolves the AWS region embedded in a region-bearing execute-api virtual host, e.g.
     * {@code {apiId}.execute-api.{region}.localhost:4566} or the real
     * {@code {apiId}.execute-api.{region}.amazonaws.com}. A WebSocket handshake carries no
     * SigV4 {@code Authorization} header, so a region-bearing host is the only place the region
     * is available there. Returns {@code null} when the host is null, is not an execute-api host,
     * or carries no region label — including Floci's built-in suffixes
     * ({@code …execute-api.localhost[.floci.io|.localstack.cloud]}), which have no region — so the
     * caller falls back (default region and/or a cross-region apiId lookup) rather than treating
     * {@code localhost} as a region.
     */
    public String resolveRegionFromHost(String host) {
        if (host == null || host.isEmpty()) {
            return null;
        }
        Matcher matcher = HOST_REGION_PATTERN.matcher(host);
        if (!matcher.find()) {
            return null;
        }
        // Region ids are lowercase (as are the region-scoped API store keys); normalize an
        // uppercase host label like US-EAST-1 so the lookup does not 403 on a casing mismatch.
        String label = matcher.group(1).toLowerCase(Locale.ROOT);
        return AwsRegions.isRegionId(label) ? label : null;
    }

    /**
     * The Region a regional service endpoint's host names, as {@code bedrock-runtime.us-west-2.amazonaws.com} and
     * Floci's {@code bedrock-runtime.us-west-2.localhost.floci.io} do: its second label, when that is a published
     * Region id. Null for a host naming none, as {@code localhost} does. A request carrying no SigV4 credential scope,
     * such as one authenticated with a long-term Amazon Bedrock API key, has its endpoint's host to name its Region.
     */
    public String resolveRegionFromServiceHost(String host) {
        if (host == null || host.isEmpty()) {
            return null;
        }
        int port = host.lastIndexOf(':');
        String[] labels = (port < 0 ? host : host.substring(0, port)).split("\\.");
        if (labels.length < 3) {
            return null;
        }
        String label = labels[1].toLowerCase(Locale.ROOT);
        return AwsRegions.isRegionId(label) ? label : null;
    }

    public String getDefaultRegion() {
        return defaultRegion;
    }

    public String getDefaultAccountId() {
        return defaultAccountId;
    }

    public String getDefaultPartition() {
        return defaultPartition;
    }

    /**
     * The partition a region belongs to, for the purpose of scoping a request. A blank region
     * (no credential) is the deployment's own partition, not {@code aws}; a
     * {@code <partition>-global} pseudo-region resolves to its partition; a region the catalog
     * cannot place also falls back to the deployment's partition, because a request that
     * reaches this emulator with an unknown region is far more likely a new local region than
     * a foreign one.
     */
    public String partitionForRegion(String region) {
        if (region == null || region.isBlank()) {
            return defaultPartition;
        }
        return AwsPartitions.forRegion(region).map(AwsPartition::id).orElse(defaultPartition);
    }

    /**
     * Whether the ARN's partition is the one {@link #partitionForRegion} places its Region in, which is the
     * partition {@link #buildArn} mints with: a Region no partition holds belongs to the deployment's own.
     */
    public boolean inRegionPartition(AwsArnUtils.Arn arn) {
        return arn.partition().equals(partitionForRegion(arn.region()));
    }

    private RequestContext requestContext() {
        return requestContextProxy.get();
    }

    /**
     * The partition of the current request when called from a request context, or the
     * deployment's partition otherwise (async workers, startup, tests).
     */
    public String getPartition() {
        if (requestContextInstance != null) {
            try {
                String partition = requestContext().getPartition();
                if (partition != null) {
                    return partition;
                }
            } catch (ContextNotActiveException ignored) {
                // outside request scope: fall through to the deployment partition
            }
        }
        return defaultPartition;
    }

    /**
     * The Region the global services of the current request's partition live in ({@code us-east-1}
     * in {@code aws}, {@code cn-northwest-1} in {@code aws-cn}), or of the deployment's partition
     * outside a request.
     */
    public String getGlobalRegion() {
        return AwsPartitions.byId(getPartition()).implicitGlobalRegion();
    }

    /**
     * Returns the region for the current request when called from a request context,
     * or the configured default region otherwise (async workers, startup, tests).
     */
    public String getRegion() {
        if (requestContextInstance != null) {
            try {
                return regionOrDefault(requestContext().getRegion(), defaultRegion);
            } catch (ContextNotActiveException ignored) {
                // outside request scope — fall through to default
            }
        }
        return defaultRegion;
    }

    /** The supplied Region, including blank or custom labels, or the fallback only when it is null. */
    public static String regionOrDefault(String region, String defaultRegion) {
        return region == null ? defaultRegion : region;
    }

    /**
     * The Region {@code arn} names: the default Region for a record stored without an ARN, or with one that names
     * none, as records stored before their service kept them per Region are.
     */
    public String regionOf(String arn) {
        return AwsArnUtils.regionIfArn(arn).orElseGet(this::getDefaultRegion);
    }

    /** Whether a resource whose ARN is {@code arn} is of the request's Region, as {@link #regionOf} reads it. */
    public boolean inRequestRegion(String arn) {
        return getRegion().equals(regionOf(arn));
    }

    /**
     * Returns the account ID for the current request when called from a request context,
     * or the configured default account ID otherwise (async workers, startup, tests).
     */
    public String getAccountId() {
        if (requestContextInstance != null) {
            try {
                String accountId = requestContext().getAccountId();
                if (accountId != null) {
                    return accountId;
                }
            } catch (ContextNotActiveException ignored) {
                // outside request scope — fall through to default
            }
        }
        return defaultAccountId;
    }

    /**
     * Mints a regional ARN, deriving the partition from {@code region} the same way
     * {@link #partitionForRegion} scopes the request, so a region no partition publishes (served
     * only with {@code floci.partitions.allow-unknown-regions}) gets the deployment's partition
     * here too rather than {@code aws}. A blank region means a global service, whose partition is
     * the request's rather than something the region can say, so it routes to
     * {@link #buildGlobalArn(String, String)}.
     */
    public String buildArn(String service, String region, String resource) {
        return buildArn(service, region, getAccountId(), resource);
    }

    /** Mints an ARN for an explicit owner, including during background restoration. */
    public String buildArn(String service, String region, String accountId, String resource) {
        if (region == null || region.isBlank()) {
            return buildGlobalArn(service, accountId, resource);
        }
        return new AwsArnUtils.Arn(partitionForRegion(region), service, region, accountId, resource).toString();
    }

    /** Mints a regionless ARN ({@code arn:<partition>:iam::<account>:...}) in the request's partition. */
    public String buildGlobalArn(String service, String resource) {
        return buildGlobalArn(service, getAccountId(), resource);
    }

    public String buildGlobalArn(String service, String accountId, String resource) {
        return AwsArnUtils.Arn.global(getPartition(), service, accountId, resource).toString();
    }
}
