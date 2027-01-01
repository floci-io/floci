package io.floci.aws.services.cloudfront;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.LocalStackParity;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CertificateReferenceResolver;
import io.floci.aws.core.common.CloudFrontEdgeDomain;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestHost;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.acm.AcmCertificateReferenceProvider.CertificateReference;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.model.Certificate;
import io.floci.aws.services.acm.model.DomainValidation;
import io.floci.aws.services.cloudfront.model.CacheBehavior;
import io.floci.aws.services.cloudfront.model.CachePolicy;
import io.floci.aws.services.cloudfront.model.CloudFrontFunction;
import io.floci.aws.services.cloudfront.model.CloudFrontOriginAccessIdentity;
import io.floci.aws.services.cloudfront.model.ConnectionGroup;
import io.floci.aws.services.cloudfront.model.ContinuousDeploymentPolicy;
import io.floci.aws.services.cloudfront.model.DefaultCacheBehavior;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.DistributionConfig;
import io.floci.aws.services.cloudfront.model.DistributionTenant;
import io.floci.aws.services.cloudfront.model.DnsConfiguration;
import io.floci.aws.services.cloudfront.model.DomainConflict;
import io.floci.aws.services.cloudfront.model.FieldLevelEncryptionConfig;
import io.floci.aws.services.cloudfront.model.FieldLevelEncryptionProfile;
import io.floci.aws.services.cloudfront.model.Invalidation;
import io.floci.aws.services.cloudfront.model.KeyGroup;
import io.floci.aws.services.cloudfront.model.KeyValueStore;
import io.floci.aws.services.cloudfront.model.ManagedCertificateDetails;
import io.floci.aws.services.cloudfront.model.ManagedCertificateRequest;
import io.floci.aws.services.cloudfront.model.MonitoringSubscription;
import io.floci.aws.services.cloudfront.model.Origin;
import io.floci.aws.services.cloudfront.model.OriginAccessControl;
import io.floci.aws.services.cloudfront.model.OriginRequestPolicy;
import io.floci.aws.services.cloudfront.model.PublicKey;
import io.floci.aws.services.cloudfront.model.RealtimeLogConfig;
import io.floci.aws.services.cloudfront.model.ResponseHeadersPolicy;
import io.floci.aws.services.cloudfront.model.StreamingDistribution;
import io.floci.aws.services.cloudfront.model.TenantCustomizations;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServerCertificateReferenceProvider;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.ResourceRecord;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import io.floci.aws.services.wafv2.WafV2Service;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SequencedSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@ApplicationScoped
public class CloudFrontService implements ServerCertificateReferenceProvider {

    /** The file CloudFront's tags are stored in, by resource ARN, which IAM's tag lookup also reads. */
    static final String TAGS_FILE = "cloudfront-tags.json";
    private static final String CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final int MAX_CUSTOM_RESPONSE_HEADERS_POLICIES = 20;
    private static final int MAX_DISTRIBUTIONS_PER_RESPONSE_HEADERS_POLICY = 100;
    private static final SecureRandom RANDOM = new SecureRandom();
    /** The enum values in the order AWS lists them. */
    private static final List<String> OAC_ORIGIN_TYPES =
            List.of("s3", "execute-api", "lambda", "mediastore", "mediapackagev2");
    private static final List<String> OAC_SIGNING_PROTOCOLS = List.of("sigv4", "sigv4a");
    private static final List<String> OAC_SIGNING_BEHAVIORS =
            List.of("always-amz-auth", "never", "always", "no-override");
    private static final Set<String> FUNCTION_RUNTIMES = Set.of("cloudfront-js-1.0", "cloudfront-js-2.0");
    private static final int MAX_FUNCTIONS_PER_KEY_VALUE_STORE = 100;
    /**
     * The security policies {@code MinimumProtocolVersion} admits, the enumeration its shape
     * declares. {@code SSLv3} is the only one below {@code TLSv1}, which is why the floor the
     * member states for {@code sni-only} and the pair {@code InvalidProtocolSettings} names are
     * the same rule.
     */
    private static final Set<String> MINIMUM_PROTOCOL_VERSIONS = Set.of("SSLv3", "TLSv1",
            "TLSv1_2016", "TLSv1.1_2016", "TLSv1.2_2018", "TLSv1.2_2019", "TLSv1.2_2021",
            "TLSv1.2_2025", "TLSv1.3_2025");
    /** The values {@code SSLSupportMethod} admits, the enumeration its shape declares. */
    private static final Set<String> SSL_SUPPORT_METHODS = Set.of("sni-only", "vip", "static-ip");
    /** The values {@code ConnectionMode} admits, the enumeration its shape declares. */
    private static final Set<String> CONNECTION_MODES = Set.of("direct", "tenant-only");
    /** AWS names the account's automatically created connection group "default". */
    private static final String DEFAULT_CONNECTION_GROUP_NAME = "default";
    /** A distribution tenant's Name: the pattern its request shape declares (3 to 128 characters). */
    private static final Pattern TENANT_NAME = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9-.]{1,126}[a-zA-Z0-9]");
    /** The pattern a tenant parameter's Name declares, and the length its Value is held to. */
    private static final Pattern TENANT_PARAMETER_NAME = Pattern.compile("[a-zA-Z0-9-_]{1,128}");
    private static final int TENANT_PARAMETER_VALUE_MAX_LENGTH = 256;
    /**
     * A parameter in an origin's domain name or path, which each tenant's value replaces at the edge, as the
     * Developer Guide's {@code {{parameter1}}.amzn-s3-demo-logging-bucket.s3.us-east-1.amazonaws.com} reads.
     */
    private static final Pattern TENANT_PARAMETER_PLACEHOLDER = Pattern.compile("\\{\\{([^{}]+)}}");
    /**
     * What a {@code tenant-only} distribution reports as its domain name: AWS answers {@code -}, the distribution
     * being reached only through its tenants' domains.
     */
    private static final String TENANT_ONLY_DOMAIN_NAME = "-";
    /** How many parameters one origin field of a multi-tenant distribution may hold; AWS refuses a third. */
    private static final int TENANT_PARAMETERS_PER_FIELD = 2;
    /**
     * Which of the tenants claiming one domain holds it. A domain is claimed twice only while a claimant's managed
     * certificate is pending, so a tenant whose certificate does not await issue comes first, and the earliest
     * claimant among equals, whatever order the store keeps them in.
     */
    private static final Comparator<DistributionTenant> TENANT_CLAIM_ORDER =
            Comparator.comparing(DistributionTenant::awaitsManagedCertificate)
                    .thenComparing(DistributionTenant::getCreatedTime, Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparing(DistributionTenant::getId);
    /** UpdateDistributionTenant documents "up to 5 domains" for a tenant. */
    private static final int TENANT_MAX_DOMAINS = 5;
    private static final Set<String> TENANT_WEB_ACL_ACTIONS = Set.of("override", "disable");
    /**
     * A distribution tenant Id as CloudFront issues it, {@code dt_} and 27 letters and digits. AWS refuses an Id of
     * another shape with "Id format is invalid" before it looks the tenant up.
     */
    private static final Pattern TENANT_ID = Pattern.compile("dt_[A-Za-z0-9]{27}");
    private static final int TENANT_ID_SUFFIX_LENGTH = 27;
    private static final String INVALID_WEB_ACL =
            "The specified web ACL isn't valid. Specify a web ACL that was previously validated and try again.";
    private static final Set<String> TENANT_GEO_RESTRICTION_TYPES = Set.of("blacklist", "whitelist", "none");
    private static final Set<String> VALIDATION_TOKEN_HOSTS = Set.of("cloudfront", "self-hosted");
    private static final Set<String> TRANSPARENCY_LOGGING_PREFERENCES = Set.of("enabled", "disabled");
    private static final String UNVERIFIED_DOMAIN = "The provided Domain Name is not valid. Could not verify Domain "
            + "Name ownership. It may not be pointing to a valid CloudFront resource.";
    private static final String DOMAIN_NOT_ON_TENANT = "The specified domain name isn't associated with the "
            + "distribution tenant. Specify another domain name and try again.";
    private static final String NO_CERTIFICATE = "There must be at least one certificate in the distribution tenant "
            + "or distribution, or there must be a managed certificate request";
    // The model's own explanation of each DnsConfiguration status, which a Reason carries.
    private static final String DNS_INVALID_REASON = "There is either a missing DNS record or the DNS record exists "
            + "but it's using an incorrect routing endpoint. Update the DNS record to point to the correct routing "
            + "endpoint.";
    private static final String DNS_UNKNOWN_REASON = "CloudFront can't validate your DNS configuration.";
    /** The documented maximum a connection group's Name may reach (AWS's own limit). */
    private static final int CONNECTION_GROUP_NAME_MAX_LENGTH = 256;
    /**
     * The forms a member declared {@code boolean} can carry, XML giving such a value as
     * {@code true}, {@code false}, {@code 1} or {@code 0}.
     */
    private static final Map<String, Boolean> XML_BOOLEANS =
            Map.of("true", true, "1", true, "false", false, "0", false);
    /**
     * The security policy a distribution on the CloudFront domain name ends up on, whatever it
     * asked for: {@code MinimumProtocolVersion}'s own entry says that when
     * {@code CloudFrontDefaultCertificate} is true CloudFront "automatically sets the security
     * policy to TLSv1 regardless of the value that you set here".
     */
    static final String DEFAULT_CERTIFICATE_PROTOCOL_VERSION = "TLSv1";
    private static final int MAX_ORIGIN_CUSTOM_HEADERS = 30;
    private static final int MAX_CUSTOM_HEADER_NAME_LENGTH = 256;
    private static final int MAX_CUSTOM_HEADER_VALUE_LENGTH = 1_783;
    private static final int MAX_CUSTOM_HEADERS_LENGTH = 10_240;
    private static final Pattern HTTP_HEADER_NAME =
            Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");
    private static final Set<String> PROHIBITED_ORIGIN_CUSTOM_HEADERS = Set.of(
            "cache-control", "connection", "content-length", "cookie", "host", "if-match",
            "if-modified-since", "if-none-match", "if-range", "if-unmodified-since",
            "max-forwards", "pragma", "proxy-authenticate", "proxy-authorization",
            "proxy-connection", "range", "request-range", "te", "trailer", "transfer-encoding",
            "upgrade", "via", "x-real-ip");
    static final String MANAGED_CORS_AND_SECURITY_POLICY_ID =
            "e61eb60c-9c35-4d20-a928-2b84e02af89c";
    static final String MANAGED_CORS_PREFLIGHT_POLICY_ID =
            "5cc3b908-e619-4b99-88e5-2cf7f45965bd";
    static final String MANAGED_CORS_PREFLIGHT_AND_SECURITY_POLICY_ID =
            "eaab4381-ed33-4a86-88ca-d9558dc6cd63";
    static final String MANAGED_SECURITY_POLICY_ID =
            "67f7725c-6f97-4210-82d7-5512b31e9d03";
    static final String MANAGED_SIMPLE_CORS_POLICY_ID =
            "60669652-455b-4ae9-85a4-c4c02393f86c";
    private static final Map<String, ResponseHeadersPolicy> MANAGED_RESPONSE_HEADERS_POLICIES =
            managedResponseHeadersPolicies();
    static final String MANAGED_ALL_VIEWER_ORIGIN_REQUEST_POLICY_ID =
            "216adef6-5c7f-47e4-b989-5492eafa07d3";
    static final String MANAGED_ALL_VIEWER_AND_CLOUDFRONT_HEADERS_ORIGIN_REQUEST_POLICY_ID =
            "33f36d7e-f396-46d9-90e0-52428a34d9dc";
    static final String MANAGED_ALL_VIEWER_EXCEPT_HOST_HEADER_ORIGIN_REQUEST_POLICY_ID =
            "b689b0a8-53d0-40ab-baf2-68738e2966ac";
    static final String MANAGED_CORS_CUSTOM_ORIGIN_ORIGIN_REQUEST_POLICY_ID =
            "59781a5b-3903-41f3-afcb-af62929ccde1";
    static final String MANAGED_CORS_S3_ORIGIN_ORIGIN_REQUEST_POLICY_ID =
            "88a5eaf4-2fd4-4709-b370-b4c650ea3fcf";
    static final String MANAGED_MEDIATAILOR_ORIGIN_REQUEST_POLICY_ID =
            "775133bc-15f2-49f9-abea-afb2e0bf67d2";
    static final String MANAGED_HOST_HEADER_ONLY_ORIGIN_REQUEST_POLICY_ID =
            "bf0718e1-ba1e-49d1-88b1-f726733018ae";
    static final String MANAGED_USER_AGENT_REFERER_ORIGIN_REQUEST_POLICY_ID =
            "acba4595-bd28-49b8-b9fe-13317c0390fa";
    private static final Map<String, OriginRequestPolicy> MANAGED_ORIGIN_REQUEST_POLICIES =
            managedOriginRequestPolicies();
    private static final Map<String, CachePolicy> MANAGED_CACHE_POLICIES = managedCachePolicies();
    private static final String MANAGED_POLICY_ETAG = "E23ZP02F085DFQ";

    private final AccountAwareStorageBackend<Distribution> distStore;
    private final AccountAwareStorageBackend<ConnectionGroup> connectionGroupStore;
    private final AccountAwareStorageBackend<DistributionTenant> tenantStore;
    /** Copies a tenant's distribution for serving, the way storage writes and reads it back. */
    private final JsonMapper tenantViewMapper = JacksonConfig.jsonMapper();
    private final StorageBackend<String, List<Invalidation>> invalidationStore;
    private final StorageBackend<String, List<Invalidation>> tenantInvalidationStore;
    private final StorageBackend<String, CachePolicy> cachePolicyStore;
    private final StorageBackend<String, OriginRequestPolicy> orpStore;
    private final StorageBackend<String, ResponseHeadersPolicy> rhpStore;
    private final StorageBackend<String, OriginAccessControl> oacStore;
    private final StorageBackend<String, CloudFrontOriginAccessIdentity> oaiStore;
    private final StorageBackend<String, CloudFrontFunction> functionStore;
    private final StorageBackend<String, Map<String, String>> tagStore;
    private final StorageBackend<String, ContinuousDeploymentPolicy> cdpStore;
    private final StorageBackend<String, PublicKey> publicKeyStore;
    private final StorageBackend<String, KeyGroup> keyGroupStore;
    private final StorageBackend<String, RealtimeLogConfig> realtimeLogConfigStore;
    private final StorageBackend<String, StreamingDistribution> streamingDistStore;
    private final StorageBackend<String, FieldLevelEncryptionConfig> fleConfigStore;
    private final StorageBackend<String, FieldLevelEncryptionProfile> fleProfileStore;
    private final StorageBackend<String, MonitoringSubscription> monitoringStore;
    private final String accountId;
    private final RegionResolver regionResolver;
    private final IamService iamService;
    private final CertificateReferenceResolver certificates;
    private final CloudFrontKeyValueStoreService keyValueStores;
    /** Answers whether a web ACL a tenant names exists; null in a unit test that builds this service alone. */
    private final WafV2Service wafV2;
    private final AcmService acm;
    private final Route53Service route53;
    private final String configuredDomainSuffix;
    /**
     * Host suffixes under which every distribution is served as {@code <id><suffix>}, whatever
     * {@code floci.services.cloudfront.domain-suffix} makes the assigned domain name. They carry the
     * {@code cloudfront} service label on the endpoint hosts the embedded DNS resolves, the same
     * derivation API Gateway uses for {@code <id>.execute-api.<host>}, so a name that resolves to
     * Floci is also routed by it. {@code <id>.cloudfront.localhost.floci.io} and
     * {@code <id>.cloudfront.localhost} are additionally covered by the generated HTTPS
     * certificate, so a signed URL for either can be downloaded over HTTPS.
     */
    private final List<String> localDeliverySuffixes;
    private final Pattern lambdaOriginHost;

    public CloudFrontService(StorageFactory factory, EmulatorConfig config, RegionResolver regionResolver) {
        this(factory, config, regionResolver, null, null,
                new CloudFrontKeyValueStoreService(factory, regionResolver), null);
    }

    public CloudFrontService(StorageFactory factory, EmulatorConfig config, RegionResolver regionResolver,
                             IamService iamService, CertificateReferenceResolver certificates,
                             CloudFrontKeyValueStoreService keyValueStores, WafV2Service wafV2) {
        this(factory, config, regionResolver, iamService, certificates, keyValueStores, wafV2, null, null);
    }

    /**
     * @param acm requests a tenant's managed certificate; null leaves a ManagedCertificateRequest refused
     * @param route53 the DNS a {@code cloudfront}-hosted managed certificate checks; null finds no record
     */
    @Inject
    public CloudFrontService(StorageFactory factory, EmulatorConfig config, RegionResolver regionResolver,
                             IamService iamService, CertificateReferenceResolver certificates,
                             CloudFrontKeyValueStoreService keyValueStores, WafV2Service wafV2,
                             AcmService acm, Route53Service route53) {
        this.acm = acm;
        this.route53 = route53;
        this.iamService = iamService;
        this.certificates = certificates;
        this.keyValueStores = keyValueStores;
        this.wafV2 = wafV2;
        this.distStore = factory.create("cloudfront", "cloudfront-distributions.json",
                new TypeReference<Map<String, Distribution>>() {});
        this.connectionGroupStore = factory.create("cloudfront", "cloudfront-connection-groups.json",
                new TypeReference<Map<String, ConnectionGroup>>() {});
        this.tenantStore = factory.create("cloudfront", "cloudfront-distribution-tenants.json",
                new TypeReference<Map<String, DistributionTenant>>() {});
        this.invalidationStore = factory.create("cloudfront", "cloudfront-invalidations.json",
                new TypeReference<Map<String, List<Invalidation>>>() {});
        this.tenantInvalidationStore = factory.create("cloudfront", "cloudfront-tenant-invalidations.json",
                new TypeReference<Map<String, List<Invalidation>>>() {});
        this.cachePolicyStore = factory.create("cloudfront", "cloudfront-cache-policies.json",
                new TypeReference<Map<String, CachePolicy>>() {});
        this.orpStore = factory.create("cloudfront", "cloudfront-origin-request-policies.json",
                new TypeReference<Map<String, OriginRequestPolicy>>() {});
        this.rhpStore = factory.create("cloudfront", "cloudfront-response-headers-policies.json",
                new TypeReference<Map<String, ResponseHeadersPolicy>>() {});
        this.oacStore = factory.create("cloudfront", "cloudfront-oac.json",
                new TypeReference<Map<String, OriginAccessControl>>() {});
        this.oaiStore = factory.create("cloudfront", "cloudfront-oai.json",
                new TypeReference<Map<String, CloudFrontOriginAccessIdentity>>() {});
        this.functionStore = factory.create("cloudfront", "cloudfront-functions.json",
                new TypeReference<Map<String, CloudFrontFunction>>() {});
        this.tagStore = factory.create("cloudfront", TAGS_FILE,
                new TypeReference<Map<String, Map<String, String>>>() {});
        this.cdpStore = factory.create("cloudfront", "cloudfront-continuous-deployment-policies.json",
                new TypeReference<Map<String, ContinuousDeploymentPolicy>>() {});
        this.publicKeyStore = factory.create("cloudfront", "cloudfront-public-keys.json",
                new TypeReference<Map<String, PublicKey>>() {});
        this.keyGroupStore = factory.create("cloudfront", "cloudfront-key-groups.json",
                new TypeReference<Map<String, KeyGroup>>() {});
        this.realtimeLogConfigStore = factory.create("cloudfront", "cloudfront-realtime-log-configs.json",
                new TypeReference<Map<String, RealtimeLogConfig>>() {});
        this.streamingDistStore = factory.create("cloudfront", "cloudfront-streaming-distributions.json",
                new TypeReference<Map<String, StreamingDistribution>>() {});
        this.fleConfigStore = factory.create("cloudfront", "cloudfront-fle-configs.json",
                new TypeReference<Map<String, FieldLevelEncryptionConfig>>() {});
        this.fleProfileStore = factory.create("cloudfront", "cloudfront-fle-profiles.json",
                new TypeReference<Map<String, FieldLevelEncryptionProfile>>() {});
        this.monitoringStore = factory.create("cloudfront", "cloudfront-monitoring-subscriptions.json",
                new TypeReference<Map<String, MonitoringSubscription>>() {});
        this.accountId = config.defaultAccountId();
        this.regionResolver = regionResolver;
        this.configuredDomainSuffix = config.services().cloudfront().domainSuffix().orElse(null);
        this.localDeliverySuffixes = localDeliverySuffixes(config);
        this.lambdaOriginHost = lambdaOriginHost(config);
    }

    // ── Distributions ─────────────────────────────────────────────────────────

    public synchronized Distribution createDistribution(Distribution dist, Map<String, String> tags) {
        ensureAliasesAvailable(dist.getConfig(), null);
        validateOriginSettings(dist.getConfig());
        validateOriginCustomHeaders(dist.getConfig());
        validateEdgeAssociations(dist.getConfig());
        validateResponseHeadersPolicyReferences(dist.getConfig(), null);
        validateTrustedKeyGroups(dist.getConfig());
        validateOriginAccessControls(dist.getConfig());
        validateConnectionMode(dist.getConfig());
        validateTenantConfigRules(dist.getConfig());
        validateViewerCertificateSettings(dist.getConfig(), DistributionWrite.CREATE);
        applyDefaultCertificateProtocolVersion(dist.getConfig());
        return whileCertificatesHeld(dist.getConfig(), () -> {
            validateViewerCertificate(dist.getConfig());
            String id = generateDistributionId();
            dist.setId(id);
            dist.setArn(arn("distribution/" + id));
            dist.setDomainName(distributionDomainName(id, dist.getConfig(), null));
            dist.setStatus("Deployed");
            dist.setLastModifiedTime(Instant.now());
            dist.setEtag(UUID.randomUUID().toString());
            if (tags != null && !tags.isEmpty()) {
                dist.setTags(tags);
                tagStore.put(dist.getArn(), tags);
            }
            distStore.put(id, dist);
            ensureDefaultConnectionGroupForTenantOnly(dist.getConfig());
            return dist;
        });
    }

    public Distribution getDistribution(String id) {
        return distStore.get(id).orElseThrow(() ->
                new AwsException("NoSuchDistribution", "The specified distribution does not exist.", 404));
    }

    public synchronized Distribution updateDistribution(String id, String ifMatch, Distribution updated) {
        Distribution existing = getDistribution(id);
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
        ensureAliasesAvailable(updated.getConfig(), id);
        validateOriginSettings(updated.getConfig());
        validateOriginCustomHeaders(updated.getConfig());
        validateEdgeAssociations(updated.getConfig());
        validateResponseHeadersPolicyReferences(updated.getConfig(), id);
        validateTrustedKeyGroups(updated.getConfig());
        validateOriginAccessControls(updated.getConfig());
        validateConnectionMode(updated.getConfig());
        // A distribution keeps the mode it was created in; an omitted mode reads as direct, as on the create.
        if (!effectiveConnectionMode(existing).equals(effectiveConnectionMode(updated))) {
            throw new AwsException("IllegalUpdate",
                    "You can't update the ConnectionMode field for this distribution.", 400);
        }
        validateTenantConfigRules(updated.getConfig());
        validateViewerCertificateSettings(updated.getConfig(), DistributionWrite.UPDATE);
        applyDefaultCertificateProtocolVersion(updated.getConfig());
        return whileCertificatesHeld(updated.getConfig(), () -> {
            validateViewerCertificate(updated.getConfig());
            updated.setId(id);
            updated.setArn(existing.getArn());
            updated.setDomainName(distributionDomainName(id, updated.getConfig(), existing.getDomainName()));
            updated.setStatus("Deployed");
            updated.setLastModifiedTime(Instant.now());
            updated.setEtag(UUID.randomUUID().toString());
            updated.setTags(existing.getTags());
            distStore.put(id, updated);
            ensureDefaultConnectionGroupForTenantOnly(updated.getConfig());
            return updated;
        });
    }

    /**
     * The account's default connection group stands behind every {@code tenant-only} distribution, so
     * it is minted with the first one. The update calls it too, so a {@code tenant-only} distribution
     * stored without the group gets it.
     */
    private void ensureDefaultConnectionGroupForTenantOnly(DistributionConfig config) {
        if (isTenantOnly(config)) {
            ensureDefaultConnectionGroup();
        }
    }

    @Override
    public List<Reference> serverCertificateReferences() {
        List<Reference> references = new ArrayList<>();
        for (Distribution distribution : distStore.scan(k -> true)) {
            String certificateId = iamCertificateId(distribution.getConfig());
            if (certificateId != null) {
                references.add(new Reference(certificateId, "distribution " + distribution.getId()));
            }
        }
        return references;
    }

    /**
     * The ACM certificates the distributions serve, each held by its distribution, so ACM lists the
     * distribution in {@code InUseBy} and refuses to delete the certificate. Like
     * {@link #serverCertificateReferences} it reads a copy of the store and takes no monitor.
     */
    public List<CertificateReference> acmCertificateReferences() {
        List<CertificateReference> references = new ArrayList<>();
        for (Distribution distribution : distStore.scan(k -> true)) {
            String certificateArn = acmCertificateArn(distribution.getConfig());
            if (certificateArn != null) {
                references.add(new CertificateReference(certificateArn, distribution.getArn()));
            }
        }
        // A tenant's managed certificate "can only be used through CloudFront" (ACM User Guide), by that tenant.
        for (DistributionTenant tenant : tenantStore.scan(k -> true)) {
            if (tenant.getManagedCertificateArn() != null) {
                references.add(new CertificateReference(tenant.getManagedCertificateArn(), tenant.getArn()));
            }
        }
        return references;
    }

    private static String acmCertificateArn(DistributionConfig config) {
        return viewerCertificateMember(config, "ACMCertificateArn");
    }

    /**
     * A member of the viewer certificate, or null when it is absent or blank. An element left empty
     * reaches this protocol as a blank value, so a member carried blank carries no value.
     */
    private static String viewerCertificateMember(DistributionConfig config, String member) {
        if (config == null || config.getViewerCertificate() == null) {
            return null;
        }
        String value = config.getViewerCertificate().get(member);
        return value == null || value.isBlank() ? null : value;
    }

    /**
     * The IAM certificate a distribution names, or null when the member is absent or blank. A
     * blank is what a distribution on the CloudFront domain name sends, so it names no certificate
     * rather than one that cannot be found. The {@code /cloudfront} upload path AWS documents for a
     * certificate meant for CloudFront is deliberately not enforced here. Both are set out under
     * Server Certificates in {@code docs/services/iam.md}.
     */
    private static String iamCertificateId(DistributionConfig config) {
        return viewerCertificateMember(config, "IAMCertificateId");
    }

    /**
     * Whether the request claims the certificate CloudFront serves its own domain name with. The
     * member is declared {@code boolean} in the model and reaches this protocol as text, so it is
     * held to the four forms XML gives a boolean, {@code true}, {@code false}, {@code 1} and
     * {@code 0}, rather than read for the word {@code true} alone. Anything else answers the
     * {@code InvalidArgument} this service answers a member outside its shape with, which is
     * Floci's reading: CloudFront models no error for a malformed document, and taking the value
     * for false instead would let a request dodge every rule this member governs, the refusals
     * beside a named certificate and the security policy it is overridden to alike. An absent
     * member, or one carried blank, leaves the distribution on a certificate of its own.
     */
    private static boolean cloudFrontDefaultCertificate(DistributionConfig config) {
        String claimed = viewerCertificateMember(config, "CloudFrontDefaultCertificate");
        if (claimed == null) {
            return false;
        }
        Boolean parsed = XML_BOOLEANS.get(claimed.strip().toLowerCase(Locale.ROOT));
        if (parsed == null) {
            throw new AwsException("InvalidArgument",
                    "The CloudFrontDefaultCertificate specified is not valid.", 400);
        }
        return parsed;
    }

    // Event types accepted by AWS for each association kind. Lambda@Edge runs at all
    // four points; CloudFront Functions only at the viewer edge.
    private static final Set<String> LAMBDA_EVENT_TYPES = Set.of(
            "viewer-request", "viewer-response", "origin-request", "origin-response");
    private static final Set<String> FUNCTION_EVENT_TYPES = Set.of(
            "viewer-request", "viewer-response");

    static void validateLambdaFunctionAssociations(List<Map<String, Object>> associations) {
        for (Map<String, Object> a : associations) {
            if (associationText(a.get("LambdaFunctionARN")).isEmpty()) {
                throw new AwsException("InvalidArgument",
                        "The Lambda function association must include a LambdaFunctionARN.", 400);
            }
            if (!LAMBDA_EVENT_TYPES.contains(associationText(a.get("EventType")))) {
                throw new AwsException("InvalidArgument",
                        "The event type for the Lambda function association is not valid.", 400);
            }
        }
    }

    static void validateFunctionAssociations(List<Map<String, String>> associations) {
        for (Map<String, String> a : associations) {
            if (associationText(a.get("FunctionARN")).isEmpty()) {
                throw new AwsException("InvalidArgument",
                        "The CloudFront function association must include a FunctionARN.", 400);
            }
            if (!FUNCTION_EVENT_TYPES.contains(associationText(a.get("EventType")))) {
                throw new AwsException("InvalidArgument",
                        "The event type for the CloudFront function association is not valid.", 400);
            }
        }
    }

    /**
     * Checks every behavior's edge associations, whichever way the configuration arrived: the API
     * parser checks them as it reads the XML, and a CloudFormation stack reaches only this check.
     */
    private static void validateEdgeAssociations(DistributionConfig config) {
        if (config == null) {
            return;
        }
        DefaultCacheBehavior dflt = config.getDefaultCacheBehavior();
        if (dflt != null) {
            validateEdgeAssociations(dflt.getLambdaFunctionAssociations(), dflt.getFunctionAssociations());
        }
        if (config.getCacheBehaviors() != null) {
            for (CacheBehavior behavior : config.getCacheBehaviors()) {
                validateEdgeAssociations(behavior.getLambdaFunctionAssociations(), behavior.getFunctionAssociations());
            }
        }
    }

    private static void validateEdgeAssociations(List<Map<String, Object>> lambdaAssociations,
                                                 List<Map<String, String>> functionAssociations) {
        if (lambdaAssociations != null) {
            validateLambdaFunctionAssociations(lambdaAssociations);
        }
        if (functionAssociations != null) {
            validateFunctionAssociations(functionAssociations);
        }
    }

    private static String associationText(Object value) {
        return value == null ? "" : value.toString();
    }

    /**
     * {@code ConnectionMode} is held to the enumeration its shape declares, {@code direct} or
     * {@code tenant-only}. The member has no code of its own, so a value outside the set reads as
     * the {@code InvalidArgument} this service already answers a member outside its shape with, as
     * {@code SSLSupportMethod} does. An omitted mode is kept omitted: no published sentence says
     * which mode such a distribution reads back as, nor what a {@code tenant-only} distribution
     * does with a viewer certificate it leaves out, so neither is filled in here.
     */
    private static void validateConnectionMode(DistributionConfig config) {
        if (config == null || config.getConnectionMode() == null) {
            return;
        }
        if (!CONNECTION_MODES.contains(config.getConnectionMode())) {
            throw new AwsException("InvalidArgument", "The ConnectionMode specified is not valid.", 400);
        }
    }

    /**
     * The rules a distribution's tenant settings are held to beyond their shape, as AWS answers them. A standard
     * distribution takes no {@code {{name}}} parameter in an origin path and no {@code TenantConfig}. A
     * {@code tenant-only} one takes no {@code ForwardedValues} on any cache behavior, no parameter definition that
     * is both required and given a default, and at most {@value #TENANT_PARAMETERS_PER_FIELD} parameters in an
     * origin's domain name or path, each one a parameter its {@code TenantConfig} defines. {@code IsIPV6Enabled} is
     * refused where the value is read, by {@link #refuseIpv6OnAMultiTenantDistribution}.
     */
    private static void validateTenantConfigRules(DistributionConfig config) {
        if (config == null) {
            return;
        }
        List<Origin> origins = config.getOrigins() == null ? List.of() : config.getOrigins();
        if (!isTenantOnly(config)) {
            if (origins.stream().anyMatch(origin -> !tenantParametersIn(origin.getOriginPath()).isEmpty())) {
                throw new AwsException("InvalidArgument",
                        "The parameter originPath contains one or more parameters that are not valid.", 400);
            }
            if (config.getTenantConfig() != null) {
                throw new AwsException("InvalidArgument",
                        "The parameter TenantConfig cannot be set for a direct distribution.", 400);
            }
            return;
        }
        boolean forwardedValues = config.getDefaultCacheBehavior() != null
                && config.getDefaultCacheBehavior().getForwardedValues() != null
                || config.getCacheBehaviors() != null && config.getCacheBehaviors().stream()
                .anyMatch(behavior -> behavior.getForwardedValues() != null);
        if (forwardedValues) {
            throw fieldNotForMultiTenantDistribution("ForwardedValues");
        }
        Set<String> defined = new HashSet<>();
        for (DistributionConfig.ParameterDefinition definition : parameterDefinitions(config)) {
            DistributionConfig.StringSchema schema = stringSchema(definition);
            if (schema != null && Boolean.TRUE.equals(schema.getRequired()) && schema.getDefaultValue() != null) {
                throw new AwsException("InvalidArgument", "One or more parameter definition schemas aren't valid. "
                        + "Review the parameters for the multi-tenant distribution and try again.", 400);
            }
            defined.add(definition.getName());
        }
        for (Origin origin : origins) {
            for (String field : Arrays.asList(origin.getDomainName(), origin.getOriginPath())) {
                List<String> parameters = tenantParametersIn(field);
                if (parameters.size() > TENANT_PARAMETERS_PER_FIELD) {
                    throw new AwsException("InvalidArgument", "Your request exceeds the maximum number of parameters "
                            + "per field. Specify fewer parameters and try again.", 400);
                }
                if (!defined.containsAll(parameters)) {
                    throw new AwsException("InvalidArgument", "A parameter in the DistributionConfig doesn't exist in "
                            + "the ParameterDefinitions list. Remove the parameter and try again.", 400);
                }
            }
        }
    }

    /** The string schema of a parameter definition, or null when it has none. */
    private static DistributionConfig.StringSchema stringSchema(DistributionConfig.ParameterDefinition definition) {
        return definition.getDefinition() == null ? null : definition.getDefinition().getStringSchema();
    }

    /** The parameter definitions of {@code config}'s {@code TenantConfig}; none when it has none. */
    private static List<DistributionConfig.ParameterDefinition> parameterDefinitions(DistributionConfig config) {
        List<DistributionConfig.ParameterDefinition> definitions = config == null || config.getTenantConfig() == null
                ? null : config.getTenantConfig().getParameterDefinitions();
        return definitions == null ? List.of() : definitions;
    }

    /**
     * Refuses an {@code IsIPV6Enabled} of {@code true} that a request or a stack gives a {@code tenant-only}
     * distribution, which takes its IPv6 setting from its connection group. It is checked where the value is read,
     * since the stored flag defaults to true and so can't tell whether it was given.
     *
     * @param ipv6Enabled the value as given, or null when it wasn't
     */
    public static void refuseIpv6OnAMultiTenantDistribution(String connectionMode, String ipv6Enabled) {
        if ("tenant-only".equals(connectionMode) && "true".equalsIgnoreCase(ipv6Enabled)) {
            throw fieldNotForMultiTenantDistribution("IsIPV6Enabled");
        }
    }

    /** AWS's refusal of a direct-distribution field on a multi-tenant one, naming the field. */
    private static AwsException fieldNotForMultiTenantDistribution(String field) {
        return new AwsException("InvalidArgument",
                "You can't specify the " + field + " field for a multi-tenant distribution.", 400);
    }

    /** The name of each {@code {{name}}} parameter in {@code value}, in order; none for null. */
    private static List<String> tenantParametersIn(String value) {
        if (value == null || value.indexOf('{') < 0) {
            return List.of();
        }
        return TENANT_PARAMETER_PLACEHOLDER.matcher(value).results().map(match -> match.group(1)).toList();
    }

    /**
     * Which distribution write is being validated. The two differ in one answer, the code the
     * {@code SSLv3} with {@code sni-only} pair is refused with, which is the code the operation
     * declares: {@code CreateDistribution}, {@code CreateDistributionWithTags} and
     * {@code CopyDistribution} declare {@code InvalidProtocolSettings}, where
     * {@code UpdateDistribution} has never declared it in any version of this API and has declared
     * {@code InvalidMinimumProtocolVersion} since 2015. Where no sentence settles which a caller
     * gets, the declared code is what a typed SDK can map: an undeclared one reaches such a caller
     * as a generic error, its deserializer carrying no case for it.
     */
    private enum DistributionWrite {
        CREATE("InvalidProtocolSettings"),
        UPDATE("InvalidMinimumProtocolVersion");

        private final String protocolPairCode;

        DistributionWrite(String protocolPairCode) {
            this.protocolPairCode = protocolPairCode;
        }
    }

    /**
     * The two enumerations the viewer certificate declares, and the one pair it admits apart but
     * not together. A {@code MinimumProtocolVersion} outside its set is published:
     * {@code InvalidMinimumProtocolVersion}, "The minimum protocol version specified is not
     * valid.", is modelled on both distribution writes and its own sentence names this case. An
     * {@code SSLSupportMethod} outside its set has no code of its own, so it reads here as the
     * {@code InvalidArgument} this service already answers a member outside its shape with.
     * {@code SSLv3} alongside {@code sni-only} is published as well, by
     * {@code InvalidProtocolSettings}, whose sentence names that pair and nothing else, and it is
     * the same rule as the floor {@code MinimumProtocolVersion} states for SNI, "you must specify
     * TLSv1 or higher". That code is declared on the two creates and the copy and never on the
     * update, so the code this refusal answers is the write's own, as {@link DistributionWrite}
     * sets out. The sentence stays the pair's published one either way, which keeps the two causes
     * the update answers under one code apart. The pair is read for a distribution on a certificate
     * of its own alone: on the CloudFront certificate the security policy is replaced with
     * {@code TLSv1} "regardless of the value that you set here", so the value that would make the
     * pair is discarded and refusing the request for it would contradict the override. Both
     * enumerations are read either way, a member outside the set its shape declares being outside
     * its shape whatever the distribution is on.
     */
    private static void validateViewerCertificateProtocols(DistributionConfig config,
                                                           boolean defaultCertificate,
                                                           DistributionWrite write) {
        String protocolVersion = viewerCertificateMember(config, "MinimumProtocolVersion");
        if (protocolVersion != null && !MINIMUM_PROTOCOL_VERSIONS.contains(protocolVersion)) {
            throw new AwsException("InvalidMinimumProtocolVersion",
                    "The minimum protocol version specified is not valid.", 400);
        }
        String sslSupportMethod = viewerCertificateMember(config, "SSLSupportMethod");
        if (sslSupportMethod != null && !SSL_SUPPORT_METHODS.contains(sslSupportMethod)) {
            throw new AwsException("InvalidArgument",
                    "The SSLSupportMethod specified is not valid.", 400);
        }
        if (!defaultCertificate && "SSLv3".equals(protocolVersion)
                && "sni-only".equals(sslSupportMethod)) {
            throw new AwsException(write.protocolPairCode,
                    "You cannot specify SSLv3 as the minimum protocol version if you only want to "
                            + "support only clients that support Server Name Indication (SNI).", 400);
        }
    }

    /**
     * The rules the viewer certificate's own entry states about the certificate it names, and
     * nothing else here holds a caller to. Its location is set "in one of the following fields
     * (not both)", {@code ACMCertificateArn} or {@code IAMCertificateId}; a certificate named in
     * either one "must also specify values for MinimumProtocolVersion and SSLSupportMethod"; and a
     * request that sets {@code CloudFrontDefaultCertificate} is told to "leave all other fields
     * empty", so a certificate named beside it contradicts the request's own claim. None of the
     * three refusals has a published code: {@code InvalidArgument} and
     * {@code InvalidMinimumProtocolVersion} are modelled on the distribution writes as well and no
     * sentence says which a caller gets, and the Developer Guide page enumerating what
     * {@code InvalidViewerCertificate} answers reaches none of these cases. So all three read here
     * as the certificate the request carries not being valid, which is what
     * {@code InvalidViewerCertificate} is documented for. The readings are set out in
     * {@code docs/services/cloudfront.md}. The members are held to their shape first, the claim
     * itself and then the protocol members, and all of it runs before the certificate is looked
     * up, so a request breaking a rule is refused for the rule rather than for a certificate
     * nothing matches.
     */
    private static void validateViewerCertificateSettings(DistributionConfig config,
                                                          DistributionWrite write) {
        boolean defaultCertificate = cloudFrontDefaultCertificate(config);
        validateViewerCertificateProtocols(config, defaultCertificate, write);
        String certificateArn = acmCertificateArn(config);
        String certificateId = iamCertificateId(config);
        if (certificateArn != null && certificateId != null) {
            throw new AwsException("InvalidViewerCertificate",
                    "You must specify a value for ACMCertificateArn or IAMCertificateId, not both.", 400);
        }
        if (certificateArn == null && certificateId == null) {
            return;
        }
        if (defaultCertificate) {
            throw new AwsException("InvalidViewerCertificate",
                    "You cannot specify ACMCertificateArn or IAMCertificateId when "
                            + "CloudFrontDefaultCertificate is true.", 400);
        }
        if (viewerCertificateMember(config, "MinimumProtocolVersion") == null
                || viewerCertificateMember(config, "SSLSupportMethod") == null) {
            throw new AwsException("InvalidViewerCertificate",
                    "You must specify values for MinimumProtocolVersion and SSLSupportMethod.", 400);
        }
    }

    /**
     * The one rule in this group that replaces a value instead of refusing the request.
     * {@code MinimumProtocolVersion}'s entry says that when {@code CloudFrontDefaultCertificate} is
     * true CloudFront "automatically sets the security policy to TLSv1 regardless of the value that
     * you set here", so the policy a request asks for there is overwritten and the config reads
     * back the one the distribution is really on. The parsed map is replaced rather than written
     * to, a caller inside this JVM being free to hand in one that cannot be.
     */
    private static void applyDefaultCertificateProtocolVersion(DistributionConfig config) {
        if (config == null || !cloudFrontDefaultCertificate(config)
                || DEFAULT_CERTIFICATE_PROTOCOL_VERSION.equals(
                        config.getViewerCertificate().get("MinimumProtocolVersion"))) {
            return;
        }
        Map<String, String> viewerCertificate = new LinkedHashMap<>(config.getViewerCertificate());
        viewerCertificate.put("MinimumProtocolVersion", DEFAULT_CERTIFICATE_PROTOCOL_VERSION);
        config.setViewerCertificate(viewerCertificate);
    }

    private void validateViewerCertificate(DistributionConfig config) {
        String certificateId = iamCertificateId(config);
        if (certificateId != null && iamService != null
                && iamService.findServerCertificateById(certificateId).isEmpty()) {
            throw new AwsException("InvalidViewerCertificate",
                    "The specified SSL certificate doesn't exist, isn't valid, "
                            + "or doesn't include a valid certificate chain.", 400);
        }
        String certificateArn = acmCertificateArn(config);
        if (certificateArn != null && !isExistingAcmCertificate(certificateArn)) {
            throw new AwsException("InvalidViewerCertificate",
                    "The specified SSL certificate doesn't exist, isn't valid, "
                            + "or doesn't include a valid certificate chain.", 400);
        }
    }

    /**
     * Only an ACM certificate: the resolver also answers for IAM server certificates, but one named
     * here would never be held by {@link #serverCertificateReferences}, which reads
     * {@code IAMCertificateId}.
     */
    private boolean isExistingAcmCertificate(String arn) {
        if (!AwsArnUtils.isArn(arn)) {
            return false;
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        return "acm".equals(parsed.service())
                && (certificates == null || certificates.exists(parsed.region(), arn));
    }

    /**
     * Runs a write that may record a certificate reference while the certificate's owner holds the
     * lock its delete takes, IAM's for {@code DeleteServerCertificate} and ACM's for
     * {@code DeleteCertificate}, so the certificate cannot be deleted between
     * {@link #validateViewerCertificate} and the store write. Without the guard the delete sees no
     * reference, because the distribution is not saved yet, and the distribution is left holding a
     * certificate that is gone. IAM's lock is taken first, the order the resolver uses.
     */
    private <T> T whileCertificatesHeld(DistributionConfig config, Supplier<T> action) {
        String certificateArn = acmCertificateArn(config);
        Supplier<T> acmHeld = certificates == null || certificateArn == null
                ? action
                : () -> certificates.supplyWhileHeld(List.of(certificateArn), action);
        if (iamService == null || iamCertificateId(config) == null) {
            // Nothing to order with IAM. A distribution that names no IAM certificate cannot be
            // left holding one, and the scan reads a copy of the store rather than a live
            // collection, so this write cannot disturb it either. Taking the lock anyway would make
            // every distribution write wait on a certificate delete, and the other way round.
            return acmHeld.get();
        }
        return iamService.supplyWithServerCertificatesHeld(acmHeld);
    }

    private static void validateOriginSettings(DistributionConfig config) {
        if (config == null || config.getOrigins() == null) {
            return;
        }
        for (Origin origin : config.getOrigins()) {
            requireRange("InvalidArgument", "ConnectionAttempts",
                    origin.getConnectionAttempts(),
                    CloudFrontOriginTimeouts.MIN_CONNECTION_ATTEMPTS,
                    CloudFrontOriginTimeouts.MAX_CONNECTION_ATTEMPTS, "");
            requireRange("InvalidArgument", "ConnectionTimeout",
                    origin.getConnectionTimeout(),
                    CloudFrontOriginTimeouts.MIN_CONNECTION_TIMEOUT_SECONDS,
                    CloudFrontOriginTimeouts.MAX_CONNECTION_TIMEOUT_SECONDS, " seconds");
            Map<String, Object> customOriginConfig = origin.getCustomOriginConfig();
            int originReadTimeout = CloudFrontOriginTimeouts.DEFAULT_ORIGIN_READ_TIMEOUT_SECONDS;
            if (customOriginConfig != null) {
                requireRange("InvalidOriginReadTimeout", "OriginReadTimeout",
                        asIntOrNull(customOriginConfig.get("OriginReadTimeout")),
                        CloudFrontOriginTimeouts.MIN_ORIGIN_READ_TIMEOUT_SECONDS,
                        CloudFrontOriginTimeouts.MAX_ORIGIN_READ_TIMEOUT_SECONDS, " seconds");
                requireRange("InvalidOriginKeepaliveTimeout", "OriginKeepaliveTimeout",
                        asIntOrNull(customOriginConfig.get("OriginKeepaliveTimeout")),
                        CloudFrontOriginTimeouts.MIN_ORIGIN_KEEPALIVE_TIMEOUT_SECONDS,
                        CloudFrontOriginTimeouts.MAX_ORIGIN_KEEPALIVE_TIMEOUT_SECONDS, " seconds");
                Integer readTimeout = asIntOrNull(customOriginConfig.get("OriginReadTimeout"));
                if (readTimeout != null) {
                    originReadTimeout = readTimeout;
                }
            }
            validateResponseCompletionTimeout(origin.getResponseCompletionTimeout(), originReadTimeout);
        }
    }

    /**
     * The completion timeout bounds the whole request to the origin, so it cannot be shorter than
     * the read timeout it contains. Create and update both run this, whichever path the request
     * came from, so a distribution created through the XML API and one created through
     * CloudFormation are held to the same rule.
     */
    private static void validateResponseCompletionTimeout(Integer completionTimeout, int originReadTimeout) {
        if (completionTimeout == null) {
            return;
        }
        if (completionTimeout < 0) {
            throw new AwsException("InvalidArgument",
                    "The parameter ResponseCompletionTimeout must be a non-negative integer.", 400);
        }
        if (completionTimeout > 0 && completionTimeout < originReadTimeout) {
            throw new AwsException(
                    "InvalidArgument",
                    "The parameter ResponseCompletionTimeout must be greater than or "
                            + "equal to OriginReadTimeout.",
                    400);
        }
    }

    private static void requireRange(String errorCode, String field, Integer value,
            int min, int max, String unit) {
        if (value != null && (value < min || value > max)) {
            throw new AwsException(
                    errorCode,
                    "The parameter " + field + " must be between " + min + " and " + max + unit + ".",
                    400);
        }
    }

    private static Integer asIntOrNull(Object value) {
        if (value instanceof Integer intValue) {
            return intValue;
        }
        if (value instanceof String text) {
            try {
                return Integer.valueOf(text);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static void validateOriginCustomHeaders(DistributionConfig config) {
        if (config == null || config.getOrigins() == null) {
            return;
        }
        for (Origin origin : config.getOrigins()) {
            List<Map<String, String>> headers = origin.getCustomHeaders();
            if (headers == null) {
                continue;
            }
            if (headers.size() > MAX_ORIGIN_CUSTOM_HEADERS) {
                throw new AwsException(
                        "TooManyOriginCustomHeaders",
                        "Your request contains too many origin custom headers.",
                        400);
            }
            int combinedLength = 0;
            Set<String> names = new HashSet<>();
            for (Map<String, String> header : headers) {
                String name = header == null ? null : header.get("HeaderName");
                String value = header == null ? null : header.get("HeaderValue");
                if (name == null || name.isBlank() || value == null
                        || name.length() > MAX_CUSTOM_HEADER_NAME_LENGTH
                        || value.length() > MAX_CUSTOM_HEADER_VALUE_LENGTH
                        || !HTTP_HEADER_NAME.matcher(name).matches()
                        || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
                    throw invalidOriginCustomHeader("Invalid origin custom header name or value");
                }
                String normalized = name.toLowerCase(Locale.ROOT);
                if (PROHIBITED_ORIGIN_CUSTOM_HEADERS.contains(normalized)
                        || normalized.startsWith("x-amz-") || normalized.startsWith("x-edge-")) {
                    throw invalidOriginCustomHeader("Prohibited origin custom header: " + name);
                }
                if (!names.add(normalized)) {
                    throw invalidOriginCustomHeader("Duplicate origin custom header: " + name);
                }
                combinedLength += name.length() + value.length();
                if (combinedLength > MAX_CUSTOM_HEADERS_LENGTH) {
                    throw invalidOriginCustomHeader("Origin custom headers exceed the size quota");
                }
            }
        }
    }

    private static AwsException invalidOriginCustomHeader(String message) {
        return new AwsException("InvalidArgument", message, 400);
    }

    public synchronized void deleteDistribution(String id, String ifMatch) {
        Distribution existing = getDistribution(id);
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
        if (existing.getConfig() != null && existing.getConfig().isEnabled()) {
            throw new AwsException("DistributionNotDisabled",
                    "The distribution you are trying to delete has not been disabled.", 409);
        }
        distStore.delete(id);
        invalidationStore.delete(id);
        tagStore.delete(existing.getArn());
        tagStore.delete("distribution/" + id);
        clearViewerFallbackReferences(id);
    }

    /**
     * Removes a distribution and its associated invalidations/tags without the disable/If-Match guards
     * enforced by {@link #deleteDistribution(String, String)}. Used by CloudFormation stack deletion,
     * which owns the resource lifecycle at the stack level.
     */
    public synchronized void removeDistribution(String id) {
        Distribution existing = distStore.get(id).orElse(null);
        distStore.delete(id);
        invalidationStore.delete(id);
        if (existing != null) {
            tagStore.delete(existing.getArn());
        }
        tagStore.delete("distribution/" + id);
        clearViewerFallbackReferences(id);
    }

    /**
     * Drops the {@code ViewerFallback} reference of every connection group that named the deleted
     * distribution. AWS documents no in-use error for a fallback distribution, so the delete
     * succeeds and the groups it stood behind read back without a fallback.
     */
    private void clearViewerFallbackReferences(String distributionId) {
        for (ConnectionGroup group : connectionGroupStore.scan(k -> true)) {
            if (distributionId.equals(group.getViewerFallbackDistributionId())) {
                group.setViewerFallbackDistributionId(null);
                connectionGroupStore.put(group.getId(), group);
            }
        }
    }

    public List<Distribution> listDistributions(String marker, int maxItems) {
        List<Distribution> all = new ArrayList<>(distStore.scan(k -> true));
        all.sort((a, b) -> a.getId().compareTo(b.getId()));
        return paginate(all, marker, maxItems, Distribution::getId);
    }

    public synchronized void associateAlias(String targetDistributionId, String alias) {
        if (alias == null || alias.isBlank()) {
            throw new AwsException("InvalidArgument", "The alias must not be empty.", 400);
        }
        Distribution dist = getDistribution(targetDistributionId);
        if (dist.getConfig() == null) {
            throw new AwsException("InvalidArgument", "The target distribution has no configuration.", 400);
        }
        if (tenantHoldsDomain(alias)) {
            throw domainTaken();
        }
        for (Distribution candidate : distStore.scan(k -> true)) {
            if (targetDistributionId.equals(candidate.getId()) || candidate.getConfig() == null
                    || candidate.getConfig().getAliases() == null) {
                continue;
            }
            List<String> previousAliases = candidate.getConfig().getAliases();
            List<String> remaining = new ArrayList<>(previousAliases);
            remaining.removeIf(existing -> alias.equalsIgnoreCase(existing));
            if (remaining.size() != previousAliases.size()) {
                candidate.getConfig().setAliases(remaining);
                candidate.setEtag(UUID.randomUUID().toString());
                candidate.setLastModifiedTime(Instant.now());
                distStore.put(candidate.getId(), candidate);
            }
        }

        List<String> aliases = dist.getConfig().getAliases();
        if (aliases == null) {
            aliases = new ArrayList<>();
        } else {
            aliases = new ArrayList<>(aliases);
        }
        aliases.removeIf(existing -> alias.equalsIgnoreCase(existing));
        aliases.add(alias);
        dist.getConfig().setAliases(aliases);
        dist.setEtag(UUID.randomUUID().toString());
        dist.setLastModifiedTime(Instant.now());
        distStore.put(targetDistributionId, dist);
    }

    public boolean hasDistributions() {
        return !distStore.isEmptyInAllAccounts();
    }

    /**
     * Finds the distribution whose data-plane requests should be served for the given {@code Host}
     * header. A distribution matches when the host equals its assigned CloudFront domain name
     * ({@code <id>.cloudfront.net}), one of its alternate domain names (CNAME aliases), or one of
     * the local delivery hostnames {@code <id>.cloudfront.localhost.floci.io} and
     * {@code <id>.cloudfront.localhost}. A {@code tenant-only} distribution matches none of these: it is reached
     * through its tenants' domains, where it answers as {@link #tenantView} describes. An exact name, an alias's or
     * a tenant's, wins over a wildcard. Any port suffix is ignored and matching is case-insensitive. Returns
     * {@code null} when nothing matches.
     */
    public Distribution findByHost(String host) {
        if (host == null || host.isBlank()) {
            return null;
        }
        String hostname = RequestHost.withoutPort(host);
        // Every request gets here once a distribution exists, so this lookup avoids copying strings.
        String rawPrefix = AccountAwareStorageBackend.rawKey(distStore.accountId(), "");
        List<Distribution> distributions = distStore.scanRaw(rawKey -> rawKey.startsWith(rawPrefix)).stream()
                .filter(dist -> !isTenantOnly(dist.getConfig()))
                .toList();
        for (Distribution dist : distributions) {
            if (hostname.equalsIgnoreCase(dist.getDomainName())) {
                return dist;
            }
        }
        for (Distribution dist : distributions) {
            DistributionConfig cfg = dist.getConfig();
            if (cfg != null && cfg.getAliases() != null) {
                for (String alias : cfg.getAliases()) {
                    if (hostname.equalsIgnoreCase(alias)) {
                        return dist;
                    }
                }
            }
        }
        for (Distribution dist : distributions) {
            if (matchesLocalDeliveryHost(hostname, dist.getId())) {
                return dist;
            }
        }
        String tenantRawPrefix = AccountAwareStorageBackend.rawKey(tenantStore.accountId(), "");
        List<DistributionTenant> tenants = tenantStore.isEmptyInAllAccounts() ? List.of()
                : tenantStore.scanRaw(rawKey -> rawKey.startsWith(tenantRawPrefix));
        if (tenants.stream().anyMatch(tenant -> containsIgnoreCase(tenant.getDomains(), hostname))) {
            return tenantView(holderOf(hostname, tenants));
        }
        Distribution best = null;
        int bestSpecificity = -1;
        for (Distribution dist : distributions) {
            DistributionConfig cfg = dist.getConfig();
            if (cfg == null || cfg.getAliases() == null) {
                continue;
            }
            for (String alias : cfg.getAliases()) {
                if (wildcardAliasMatches(alias, hostname) && alias.length() > bestSpecificity) {
                    best = dist;
                    bestSpecificity = alias.length();
                }
            }
        }
        String bestTenantDomain = null;
        for (DistributionTenant tenant : tenants) {
            for (String domain : tenant.getDomains() == null ? List.<String>of() : tenant.getDomains()) {
                if (wildcardAliasMatches(domain, hostname) && domain.length() > bestSpecificity) {
                    bestTenantDomain = domain;
                    bestSpecificity = domain.length();
                }
            }
        }
        return bestTenantDomain != null ? tenantView(holderOf(bestTenantDomain, tenants)) : best;
    }

    /**
     * The tenant among {@code tenants} that holds {@code domain}, which at least one of them claims. A pending managed
     * certificate may have issued since the tenants were read, so when a claimant awaits one the claim is settled the
     * way GetDistributionTenantByDomain settles it, reading ACM; otherwise without the lock. Null when the claimants
     * were deleted in between; any other failure, ACM's included, is the request's.
     */
    private DistributionTenant holderOf(String domain, List<DistributionTenant> tenants) {
        List<DistributionTenant> claimants = tenants.stream()
                .filter(tenant -> containsIgnoreCase(tenant.getDomains(), domain))
                .toList();
        if (claimants.stream().noneMatch(DistributionTenant::awaitsManagedCertificate)) {
            return claimants.stream().min(TENANT_CLAIM_ORDER).orElse(null);
        }
        try {
            return getDistributionTenantByDomain(domain);
        } catch (AwsException e) {
            if (!"EntityNotFound".equals(e.getErrorCode())) {
                throw e;
            }
            return null;
        }
    }

    /**
     * What a viewer request for one of {@code tenant}'s domains is served by: a copy of the tenant's multi-tenant
     * distribution whose origins carry the tenant's parameters, the stored distribution left as it is. Each
     * {@code {{name}}} in an origin's domain name and path takes the tenant's value, or the default the
     * distribution's {@code TenantConfig} defines for a parameter the tenant leaves out. The copy is enabled only
     * while the distribution, the tenant and its connection group all are (a disabled tenant "won't serve traffic").
     * A domain that is inactive, the tenant's managed certificate still pending, is not served at all
     * ({@code null}), as the Developer Guide has CloudFront not respond to viewer requests for it; nor is a tenant
     * whose distribution isn't {@code tenant-only}.
     */
    private Distribution tenantView(DistributionTenant tenant) {
        if (tenant == null || tenant.awaitsManagedCertificate()) {
            return null;
        }
        Distribution parent = distStore.get(tenant.getDistributionId()).orElse(null);
        if (parent == null || !isTenantOnly(parent.getConfig())) {
            return null;
        }
        ConnectionGroup group = tenant.getConnectionGroupId() == null ? null
                : connectionGroupStore.get(tenant.getConnectionGroupId()).orElse(null);
        Distribution view = tenantViewMapper.convertValue(parent, Distribution.class);
        DistributionConfig config = view.getConfig();
        config.setEnabled(parent.getConfig().isEnabled() && !Boolean.FALSE.equals(tenant.getEnabled())
                && (group == null || !Boolean.FALSE.equals(group.getEnabled())));
        Map<String, String> values = tenantParameterValues(parent.getConfig(), tenant);
        for (Origin origin : config.getOrigins() == null ? List.<Origin>of() : config.getOrigins()) {
            origin.setDomainName(withTenantParameters(origin.getDomainName(), values));
            origin.setOriginPath(withTenantParameters(origin.getOriginPath(), values));
        }
        // The distribution itself has no domain name; the tenant is reached through its connection group.
        if (group != null && group.getRoutingEndpoint() != null) {
            view.setDomainName(group.getRoutingEndpoint());
        }
        return view;
    }

    /** Each parameter's value for {@code tenant}: its own, or the default its distribution defines. */
    private static Map<String, String> tenantParameterValues(DistributionConfig config, DistributionTenant tenant) {
        Map<String, String> values = new LinkedHashMap<>();
        for (DistributionConfig.ParameterDefinition definition : parameterDefinitions(config)) {
            DistributionConfig.StringSchema schema = stringSchema(definition);
            if (definition.getName() != null && schema != null && schema.getDefaultValue() != null) {
                values.put(definition.getName(), schema.getDefaultValue());
            }
        }
        if (tenant.getParameters() != null) {
            values.putAll(tenant.getParameters());
        }
        return values;
    }

    /** {@code value} with each {@code {{name}}} that has a value replaced by it; one without a value stays. */
    private static String withTenantParameters(String value, Map<String, String> values) {
        if (value == null || value.indexOf('{') < 0) {
            return value;
        }
        Matcher placeholder = TENANT_PARAMETER_PLACEHOLDER.matcher(value);
        return placeholder.replaceAll(match -> Matcher.quoteReplacement(
                values.getOrDefault(match.group(1), match.group())));
    }

    /**
     * A distribution's domain name: {@code -} for a {@code tenant-only} one, and otherwise the one it has, or a new
     * one on the create.
     */
    private String distributionDomainName(String id, DistributionConfig config, String current) {
        if (isTenantOnly(config)) {
            return TENANT_ONLY_DOMAIN_NAME;
        }
        return current == null ? domainNameFor(id) : current;
    }

    private static boolean isTenantOnly(DistributionConfig config) {
        return config != null && "tenant-only".equals(config.getConnectionMode());
    }

    /**
     * The domain name a new distribution is served under. AWS assigns a lower-case host, and a
     * browser lower-cases the authority it sends, so an upper-case id in the host would never match
     * the resource a signed URL was signed for. The suffix is the request partition's unless one
     * is configured.
     */
    private String domainNameFor(String id) {
        return id.toLowerCase(Locale.ROOT) + "."
                + CloudFrontEdgeDomain.domainSuffix(configuredDomainSuffix, regionResolver.getPartition());
    }

    private static List<String> localDeliverySuffixes(EmulatorConfig config) {
        SequencedSet<String> endpointHosts = new LinkedHashSet<>();
        endpointHosts.add("localhost");
        EmbeddedDnsServer.BUILTIN_SUFFIXES.forEach(endpointHosts::add);
        config.hostname().ifPresent(endpointHosts::add);
        LocalStackParity.withDnsSuffixes(config.dns().extraSuffixes()).ifPresent(endpointHosts::addAll);
        return endpointHosts.stream()
                .map(host -> ".cloudfront." + host.toLowerCase(Locale.ROOT))
                .toList();
    }

    /** True when {@code hostname} is the local delivery host of the distribution with this id. */
    private boolean matchesLocalDeliveryHost(String hostname, String id) {
        int idLength = id.length();
        for (String suffix : localDeliverySuffixes) {
            if (hostname.length() == idLength + suffix.length()
                    && hostname.regionMatches(true, 0, id, 0, idLength)
                    && hostname.regionMatches(true, idLength, suffix, 0, suffix.length())) {
                return true;
            }
        }
        return false;
    }

    private void ensureAliasesAvailable(DistributionConfig config, String currentDistributionId) {
        if (config == null || config.getAliases() == null) {
            return;
        }
        for (String requested : config.getAliases()) {
            if (requested == null || requested.isBlank()) {
                continue;
            }
            if (tenantHoldsDomain(requested)) {
                throw domainTaken();
            }
            for (Distribution existing : distStore.scan(k -> true)) {
                if (existing.getId().equals(currentDistributionId) || existing.getConfig() == null
                        || existing.getConfig().getAliases() == null) {
                    continue;
                }
                for (String assigned : existing.getConfig().getAliases()) {
                    if (requested.equalsIgnoreCase(assigned)) {
                        throw domainTaken();
                    }
                }
            }
        }
    }

    private static boolean wildcardAliasMatches(String alias, String hostname) {
        if (alias == null || !alias.startsWith("*.") || hostname == null) {
            return false;
        }
        String suffix = alias.substring(1);          // ".example.com"
        if (hostname.length() <= suffix.length()
                || !hostname.regionMatches(true, hostname.length() - suffix.length(),
                        suffix, 0, suffix.length())) {
            return false;
        }
        // A CloudFront wildcard replaces exactly one label, so the part standing in for the "*"
        // must not itself contain a dot: "*.example.com" covers marketing.example.com but not
        // marketing.product.example.com. AWS is explicit that names at a level higher or lower
        // than the wildcard are not covered.
        return hostname.lastIndexOf('.', hostname.length() - suffix.length() - 1) < 0;
    }

    // ── Connection groups ─────────────────────────────────────────────────────

    /**
     * {@code tenant-only} distributions are served through a connection group, so the first one an
     * account creates mints the account's default group (AWS documents this: "CloudFront creates
     * the default connection group for you when you create a multi-tenant distribution"). It comes
     * out enabled and {@code Deployed} like the AWS CLI example of a real account's default group,
     * and it can never be deleted.
     */
    public synchronized ConnectionGroup ensureDefaultConnectionGroup() {
        for (ConnectionGroup group : connectionGroupStore.scan(k -> true)) {
            if (Boolean.TRUE.equals(group.getIsDefault())) {
                return group;
            }
        }
        ConnectionGroup group = new ConnectionGroup();
        fillNewConnectionGroup(group, DEFAULT_CONNECTION_GROUP_NAME, null, true, true, null);
        group.setIsDefault(true);
        connectionGroupStore.put(group.getId(), group);
        return group;
    }

    public synchronized ConnectionGroup createConnectionGroup(String name, String anycastIpListId,
                                                              Boolean enabled, Boolean ipv6Enabled,
                                                              String viewerFallbackDistributionId,
                                                              Map<String, String> tags) {
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidArgument", "The Name specified is not valid.", 400);
        }
        if (name.length() > CONNECTION_GROUP_NAME_MAX_LENGTH) {
            throw new AwsException("InvalidArgument", "The Name specified is not valid.", 400);
        }
        for (ConnectionGroup group : connectionGroupStore.scan(k -> true)) {
            if (name.equals(group.getName())) {
                throw new AwsException("EntityAlreadyExists",
                        "The connection group " + name + " already exists.", 409);
            }
        }
        requireDistributionExists(viewerFallbackDistributionId);
        ConnectionGroup group = new ConnectionGroup();
        fillNewConnectionGroup(group, name, anycastIpListId, enabled, ipv6Enabled, viewerFallbackDistributionId);
        if (tags != null && !tags.isEmpty()) {
            group.setTags(tags);
            tagStore.put(group.getArn(), tags);
        }
        connectionGroupStore.put(group.getId(), group);
        return group;
    }

    /** AWS issues connection group ids as cg_ + 24 characters (see the AWS CLI examples). */
    private void fillNewConnectionGroup(ConnectionGroup group, String name, String anycastIpListId,
                                        Boolean enabled, Boolean ipv6Enabled,
                                        String viewerFallbackDistributionId) {
        String id = "cg_" + randomIdSuffix(24);
        group.setId(id);
        group.setArn(regionResolver.buildGlobalArn("cloudfront", "connection-group/" + id));
        group.setName(name);
        group.setAnycastIpListId(anycastIpListId);
        group.setEnabled(enabled != null && enabled);
        group.setIpv6Enabled(ipv6Enabled == null || ipv6Enabled);
        group.setIsDefault(false);
        group.setStatus("Deployed");
        group.setRoutingEndpoint(routingEndpointFor());
        group.setCreatedTime(Instant.now());
        group.setLastModifiedTime(group.getCreatedTime());
        group.setEtag("E" + randomIdSuffix(12));
        group.setViewerFallbackDistributionId(viewerFallbackDistributionId);
    }

    private ConnectionGroup requireConnectionGroup(String id) {
        ConnectionGroup group = connectionGroupStore.get(id).orElse(null);
        if (group == null) {
            throw notFound(id);
        }
        return group;
    }

    /**
     * A connection group is addressed by its id, name or ARN everywhere the API documents
     * {@code Identifier}, and by its routing endpoint in the one lookup that takes it.
     */
    public ConnectionGroup getConnectionGroup(String identifier) {
        if (identifier == null || identifier.isBlank()) {
            throw new AwsException("InvalidArgument", "The Identifier specified is not valid.", 400);
        }
        if (AwsArnUtils.looksLikeArn(identifier)) {
            for (ConnectionGroup group : connectionGroupStore.scan(k -> true)) {
                if (identifier.equals(group.getArn())) {
                    return group;
                }
            }
            throw notFound(identifier);
        }
        ConnectionGroup group = connectionGroupStore.get(identifier).orElse(null);
        if (group != null) {
            return group;
        }
        for (ConnectionGroup candidate : connectionGroupStore.scan(k -> true)) {
            if (identifier.equals(candidate.getName())) {
                return candidate;
            }
        }
        throw notFound(identifier);
    }

    public ConnectionGroup getConnectionGroupByRoutingEndpoint(String routingEndpoint) {
        if (routingEndpoint == null || routingEndpoint.isBlank()) {
            throw new AwsException("InvalidArgument", "The RoutingEndpoint specified is not valid.", 400);
        }
        for (ConnectionGroup group : connectionGroupStore.scan(k -> true)) {
            if (routingEndpoint.equalsIgnoreCase(group.getRoutingEndpoint())) {
                return group;
            }
        }
        throw new AwsException("EntityNotFound",
                "No connection group was found for routing endpoint " + routingEndpoint + ".", 404);
    }

    public synchronized ConnectionGroup updateConnectionGroup(String id, String ifMatch,
                                                              String anycastIpListId, Boolean enabled,
                                                              Boolean ipv6Enabled,
                                                              String viewerFallbackDistributionId) {
        return updateConnectionGroup(id, ifMatch, anycastIpListId, enabled, ipv6Enabled,
                viewerFallbackDistributionId, null, null);
    }

    /**
     * The extended form the CloudFormation provisioner drives, where a template's presence of
     * {@code ViewerFallback} and of {@code Tags} is known. {@code clearViewerFallback} removes the
     * fallback distribution instead of keeping the stored one, and a non-null {@code tags} replaces
     * the group's tags wholesale (an empty map removes them all); null leaves each as it is.
     */
    public synchronized ConnectionGroup updateConnectionGroup(String id, String ifMatch,
                                                              String anycastIpListId, Boolean enabled,
                                                              Boolean ipv6Enabled,
                                                              String viewerFallbackDistributionId,
                                                              Boolean clearViewerFallback,
                                                              Map<String, String> tags) {
        requireIfMatch(ifMatch);
        ConnectionGroup group = requireConnectionGroup(id);
        requireCurrentEtag(group, ifMatch);
        requireDistributionExists(viewerFallbackDistributionId);
        if (anycastIpListId != null) {
            group.setAnycastIpListId(anycastIpListId);
        }
        if (enabled != null) {
            group.setEnabled(enabled);
        }
        if (ipv6Enabled != null) {
            group.setIpv6Enabled(ipv6Enabled);
        }
        if (Boolean.TRUE.equals(clearViewerFallback)) {
            group.setViewerFallbackDistributionId(null);
        } else if (viewerFallbackDistributionId != null) {
            group.setViewerFallbackDistributionId(viewerFallbackDistributionId);
        }
        if (tags != null) {
            replaceConnectionGroupTags(group, tags);
        }
        group.setLastModifiedTime(Instant.now());
        group.setEtag("E" + randomIdSuffix(12));
        connectionGroupStore.put(id, group);
        return group;
    }

    /** Drives the group's tags to the desired set, the model field echoing what the store keeps. */
    private void replaceConnectionGroupTags(ConnectionGroup group, Map<String, String> tags) {
        if (tags.isEmpty()) {
            tagStore.delete(group.getArn());
            group.setTags(null);
            return;
        }
        tagStore.put(group.getArn(), new LinkedHashMap<>(tags));
        group.setTags(new LinkedHashMap<>(tags));
    }

    /** One copy of the stale-If-Match refusal the group writes share. */
    private static void requireCurrentEtag(ConnectionGroup group, String ifMatch) {
        if (!group.getEtag().equals(ifMatch)) {
            throw new AwsException("PreconditionFailed",
                    "The specified If-Match didn't match the ETag header.", 412);
        }
    }

    public synchronized void deleteConnectionGroup(String id, String ifMatch) {
        requireIfMatch(ifMatch);
        ConnectionGroup group = requireConnectionGroup(id);
        requireCurrentEtag(group, ifMatch);
        if (Boolean.TRUE.equals(group.getIsDefault())) {
            throw new AwsException("CannotDeleteEntityWhileInUse",
                    "The default connection group cannot be deleted.", 409);
        }
        for (DistributionTenant tenant : tenantStore.scan(k -> true)) {
            if (id.equals(tenant.getConnectionGroupId())) {
                throw new AwsException("CannotDeleteEntityWhileInUse",
                        "The connection group is still used by a distribution tenant.", 409);
            }
        }
        if (Boolean.TRUE.equals(group.getEnabled())) {
            throw new AwsException("ResourceNotDisabled",
                    "The connection group has not been disabled.", 409);
        }
        connectionGroupStore.delete(id);
        tagStore.delete(group.getArn());
    }

    public List<ConnectionGroup> listConnectionGroups(String marker, int maxItems,
                                                      String anycastIpListIdFilter) {
        List<ConnectionGroup> all = new ArrayList<>(connectionGroupStore.scan(k -> true));
        all.removeIf(group -> anycastIpListIdFilter != null
                && !anycastIpListIdFilter.equals(group.getAnycastIpListId()));
        all.sort((a, b) -> a.getName().compareTo(b.getName()));
        return paginate(all, marker, maxItems, ConnectionGroup::getName);
    }

    /**
     * The distributions whose configuration selects one connection mode, listed like
     * {@link #listDistributions(String, int)} lists all of them. The mode is held to the
     * enumeration the shape declares, and a distribution stored without a mode reads as
     * {@code direct}: an omitted member is what an ordinary distribution sends.
     */
    public List<Distribution> listDistributionsByConnectionMode(String connectionMode, String marker,
                                                                int maxItems) {
        if (!CONNECTION_MODES.contains(connectionMode)) {
            throw new AwsException("InvalidArgument", "The ConnectionMode specified is not valid.", 400);
        }
        List<Distribution> all = new ArrayList<>(distStore.scan(k -> true));
        all.removeIf(dist -> !connectionMode.equals(effectiveConnectionMode(dist)));
        all.sort((a, b) -> a.getId().compareTo(b.getId()));
        return paginate(all, marker, maxItems, Distribution::getId);
    }

    private static String effectiveConnectionMode(Distribution dist) {
        String mode = dist.getConfig() == null ? null : dist.getConfig().getConnectionMode();
        return mode == null ? "direct" : mode;
    }

    /** A connection group's routing endpoint reads like a distribution's domain name. */
    private String routingEndpointFor() {
        return "d" + randomIdSuffix(13).toLowerCase(Locale.ROOT) + "."
                + CloudFrontEdgeDomain.domainSuffix(configuredDomainSuffix, regionResolver.getPartition());
    }

    private void requireDistributionExists(String distributionId) {
        if (distributionId == null) {
            return;
        }
        getDistribution(distributionId);
    }

    private static void requireIfMatch(String ifMatch) {
        if (ifMatch == null || ifMatch.isEmpty()) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
    }

    private static AwsException notFound(String identifier) {
        return new AwsException("EntityNotFound",
                "The connection group " + identifier + " does not exist.", 404);
    }

    /** Distributions section shared characters, reused for ids and etags. */
    private static String randomIdSuffix(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(CHARS.charAt(RANDOM.nextInt(CHARS.length())));
        }
        return sb.toString();
    }

    // ── Distribution tenants ──────────────────────────────────────────────────

    public synchronized DistributionTenant createDistributionTenant(String distributionId, String name,
                                                                    List<String> domains,
                                                                    Map<String, String> tags,
                                                                    TenantCustomizations customizations,
                                                                    Map<String, String> parameters,
                                                                    String connectionGroupId,
                                                                    Boolean enabled) {
        return createDistributionTenant(distributionId, name, domains, tags, customizations, parameters,
                connectionGroupId, enabled, null);
    }

    /** @param managedCertificate the {@code ManagedCertificateRequest}, or null when the request has none */
    public synchronized DistributionTenant createDistributionTenant(String distributionId, String name,
                                                                    List<String> domains,
                                                                    Map<String, String> tags,
                                                                    TenantCustomizations customizations,
                                                                    Map<String, String> parameters,
                                                                    String connectionGroupId,
                                                                    Boolean enabled,
                                                                    ManagedCertificateRequest managedCertificate) {
        requireTenantName(name);
        requireTenantDomains(domains);
        Distribution distribution = requireTenantOnlyDistribution(distributionId);
        requireEnabledForANewTenant(distribution);
        String groupId = connectionGroupId == null || connectionGroupId.isBlank()
                ? ensureDefaultConnectionGroup().getId()
                : getConnectionGroup(connectionGroupId).getId();
        validateTenantCustomizations(customizations, null);
        validateTenantParameters(parameters);
        requireRequiredTenantParameters(distribution, parameters);
        for (DistributionTenant existing : tenantStore.scan(k -> true)) {
            if (name.equals(existing.getName())) {
                throw new AwsException("EntityAlreadyExists",
                        "The distribution tenant " + name + " already exists.", 409);
            }
        }
        ensureTenantDomainsAvailable(domains, null);
        List<String> certificateDomains = managedCertificateDomains(managedCertificate, domains, groupId);
        DistributionTenant tenant = new DistributionTenant();
        String id = "dt_" + randomIdSuffix(TENANT_ID_SUFFIX_LENGTH);
        tenant.setId(id);
        tenant.setArn(regionResolver.buildGlobalArn("cloudfront", "distribution-tenant/" + id));
        tenant.setName(name);
        tenant.setDistributionId(distributionId);
        tenant.setConnectionGroupId(groupId);
        tenant.setDomains(new ArrayList<>(domains));
        tenant.setCustomizations(customizations);
        tenant.setParameters(parameters == null || parameters.isEmpty() ? null : new LinkedHashMap<>(parameters));
        tenant.setEnabled(enabled == null || enabled);
        tenant.setStatus("Deployed");
        tenant.setCreatedTime(Instant.now());
        tenant.setLastModifiedTime(tenant.getCreatedTime());
        tenant.setEtag("E" + randomIdSuffix(12));
        Certificate certificate = requestManagedCertificate(managedCertificate, certificateDomains);
        recordManagedCertificate(tenant, managedCertificate, certificate);
        try {
            if (tags != null && !tags.isEmpty()) {
                tagStore.put(tenant.getArn(), new LinkedHashMap<>(tags));
            }
            tenantStore.put(id, tenant);
        } catch (RuntimeException e) {
            tagStore.delete(tenant.getArn());
            releaseManagedCertificate(certificate, e);
            throw e;
        }
        return tenant;
    }

    /**
     * A tenant is addressed by its id, name or ARN wherever the API documents {@code Identifier}
     * ("You can specify the ARN, ID, or name of the distribution tenant").
     */
    public DistributionTenant getDistributionTenant(String identifier) {
        if (identifier == null || identifier.isBlank()) {
            throw tenantNotFound();
        }
        if (AwsArnUtils.looksLikeArn(identifier)) {
            for (DistributionTenant tenant : tenantStore.scan(k -> true)) {
                if (identifier.equals(tenant.getArn())) {
                    return tenant;
                }
            }
            throw tenantNotFound();
        }
        DistributionTenant tenant = tenantStore.get(identifier).orElse(null);
        if (tenant != null) {
            return tenant;
        }
        for (DistributionTenant candidate : tenantStore.scan(k -> true)) {
            if (identifier.equals(candidate.getName())) {
                return candidate;
            }
        }
        throw tenantNotFound();
    }

    /**
     * GetDistributionTenant: the tenant {@link #getDistributionTenant} finds, with its managed certificate's
     * current status recorded first, so the ETag it answers is the one UpdateDistributionTenant takes.
     */
    public synchronized DistributionTenant readDistributionTenant(String identifier) {
        DistributionTenant tenant = getDistributionTenant(identifier);
        syncManagedCertificate(tenant);
        return tenant;
    }

    /**
     * GetManagedCertificateDetails for the tenant {@code identifier} names (its id, name or ARN). A tenant that
     * never requested a managed certificate answers with no member set: they are all optional, and AWS's own
     * checks poll until {@code CertificateStatus} appears.
     */
    public synchronized ManagedCertificateDetails getManagedCertificateDetails(String identifier) {
        DistributionTenant tenant = getDistributionTenant(identifier);
        if (tenant.getManagedCertificateArn() == null) {
            return new ManagedCertificateDetails(null, null, null, List.of());
        }
        Certificate certificate = syncManagedCertificate(tenant);
        List<ManagedCertificateDetails.ValidationTokenDetail> tokens = new ArrayList<>();
        if (certificate != null && certificate.getDomainValidationOptions() != null) {
            for (DomainValidation validation : certificate.getDomainValidationOptions()) {
                if (validation.httpRedirect() != null) {
                    tokens.add(new ManagedCertificateDetails.ValidationTokenDetail(validation.domainName(),
                            validation.httpRedirect().redirectFrom(), validation.httpRedirect().redirectTo()));
                }
            }
        }
        return new ManagedCertificateDetails(tenant.getManagedCertificateArn(), tenant.getManagedCertificateStatus(),
                tenant.getManagedCertificateRequest() == null ? null
                        : tenant.getManagedCertificateRequest().validationTokenHost(), tokens);
    }

    /**
     * Records the managed certificate's current status on the tenant. AWS updates the tenant when that status
     * changes ("use the latest value for the ETag"), so a change moves the tenant's ETag. Answers the certificate,
     * or null when the tenant has none or it was deleted from ACM, which leaves the recorded status.
     */
    private Certificate syncManagedCertificate(DistributionTenant tenant) {
        if (tenant.getManagedCertificateArn() == null || acm == null) {
            return null;
        }
        Certificate certificate;
        try {
            certificate = acm.describeCertificate(tenant.getManagedCertificateArn(), certificateRegion());
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            return null;
        }
        String status = managedCertificateStatus(certificate);
        if (!status.equals(tenant.getManagedCertificateStatus())) {
            tenant.setManagedCertificateStatus(status);
            saveTenantChange(tenant);
        }
        return certificate;
    }

    /** ACM's status as CloudFront spells it, {@code PENDING_VALIDATION} as {@code pending-validation}. */
    private static String managedCertificateStatus(Certificate certificate) {
        return certificate.getStatus().name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    /** CloudFront's certificates live in its partition's global region, {@code us-east-1} in {@code aws}. */
    private String certificateRegion() {
        return regionResolver.getGlobalRegion();
    }

    /**
     * Checks a ManagedCertificateRequest and answers the domains its certificate covers: the tenant's domains, with
     * {@code PrimaryDomainName} first. HTTP validation covers no wildcard domain, which the distribution's or the
     * tenant's own certificate has to cover instead. With {@code ValidationTokenHost: cloudfront} CloudFront serves
     * the token itself, so each covered domain has to point at the tenant's connection group already; AWS refuses
     * one that does not and creates nothing. Null when there is no request.
     */
    private List<String> managedCertificateDomains(ManagedCertificateRequest request, List<String> domains,
                                                   String connectionGroupId) {
        if (request == null) {
            return null;
        }
        if (acm == null) {
            throw new AwsException("InvalidArgument", "Managed certificates are not available.", 400);
        }
        if (request.validationTokenHost() == null) {
            throw new AwsException("InvalidArgument",
                    "The ManagedCertificateRequest ValidationTokenHost must be specified.", 400);
        }
        if (!VALIDATION_TOKEN_HOSTS.contains(request.validationTokenHost())) {
            throw new AwsException("InvalidArgument",
                    "The ManagedCertificateRequest ValidationTokenHost is not valid.", 400);
        }
        if (request.certificateTransparencyLoggingPreference() != null
                && !TRANSPARENCY_LOGGING_PREFERENCES.contains(request.certificateTransparencyLoggingPreference())) {
            throw new AwsException("InvalidArgument",
                    "The ManagedCertificateRequest CertificateTransparencyLoggingPreference is not valid.", 400);
        }
        List<String> covered = new ArrayList<>();
        for (String domain : domains) {
            if (!domain.startsWith("*.") && covered.stream().noneMatch(domain::equalsIgnoreCase)) {
                covered.add(domain);
            }
        }
        if (request.primaryDomainName() != null) {
            String primary = covered.stream().filter(request.primaryDomainName()::equalsIgnoreCase).findFirst()
                    .orElseThrow(() -> new AwsException("InvalidArgument", "The ManagedCertificateRequest "
                            + "PrimaryDomainName must be one of the distribution tenant's domains.", 400));
            covered.remove(primary);
            covered.addFirst(primary);
        }
        if (covered.isEmpty()) {
            throw new AwsException("InvalidArgument", "A managed certificate can't cover a wildcard domain.", 400);
        }
        if ("cloudfront".equals(request.validationTokenHost())) {
            String routingEndpoint = getConnectionGroup(connectionGroupId).getRoutingEndpoint();
            for (String domain : covered) {
                if (!pointsAt(domain, routingEndpoint)) {
                    throw new AwsException("InvalidArgument", UNVERIFIED_DOMAIN, 400);
                }
            }
        }
        return covered;
    }

    /** Requests the certificate {@code request} asks for over {@code covered}; null when there is no request. */
    private Certificate requestManagedCertificate(ManagedCertificateRequest request, List<String> covered) {
        if (request == null) {
            return null;
        }
        String preference = request.certificateTransparencyLoggingPreference() == null ? "ENABLED"
                : request.certificateTransparencyLoggingPreference().toUpperCase(Locale.ROOT);
        return acm.requestCloudFrontManagedCertificate(covered.getFirst(), covered.subList(1, covered.size()),
                preference, certificateRegion());
    }

    private static void recordManagedCertificate(DistributionTenant tenant, ManagedCertificateRequest request,
                                                 Certificate certificate) {
        if (certificate == null) {
            return;
        }
        tenant.setManagedCertificateArn(certificate.getArn());
        tenant.setManagedCertificateRequest(request);
        tenant.setManagedCertificateStatus(managedCertificateStatus(certificate));
    }

    /** Deletes a certificate requested for a tenant change that could not be stored, so no tenant-less one stays. */
    private void releaseManagedCertificate(Certificate certificate, RuntimeException failure) {
        if (certificate == null) {
            return;
        }
        try {
            acm.deleteCertificate(certificate.getArn(), certificateRegion());
        } catch (RuntimeException e) {
            failure.addSuppressed(e);
        }
    }

    /** Whether a CNAME of {@code domain} in Floci's public Route 53 DNS names {@code target}, a {@link #dnsName}. */
    private boolean cnameNames(String domain, String target) {
        return route53.publicRecordSets(domain, "CNAME").stream()
                .anyMatch(cname -> recordValues(cname).contains(target));
    }

    /**
     * Whether {@code domain}'s public DNS in Floci's Route 53 points at {@code routingEndpoint}, by the records the
     * CloudFront Developer Guide lists: a CNAME of the domain naming the endpoint, or a TXT record naming it, at
     * {@code _cf-challenge.<domain>} or at the name the domain's type takes ({@code _www.example.com} for a
     * subdomain, {@code _.example.com} for a zone apex, {@code _*.example.com} for a wildcard).
     */
    private boolean pointsAt(String domain, String routingEndpoint) {
        if (route53 == null || routingEndpoint == null) {
            return false;
        }
        String target = dnsName(routingEndpoint);
        if (cnameNames(domain, target)) {
            return true;
        }
        String typed = route53.isPublicZoneApex(domain) ? "_." + domain : "_" + domain;
        for (String name : List.of("_cf-challenge." + domain, typed)) {
            for (ResourceRecordSet txt : route53.publicRecordSets(name, "TXT")) {
                if (recordValues(txt).contains(target)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** A record set's values as DNS names: unquoted, lower-cased, without the trailing dot. */
    private static Set<String> recordValues(ResourceRecordSet set) {
        Set<String> values = new HashSet<>();
        if (set.getRecords() != null) {
            for (ResourceRecord record : set.getRecords()) {
                if (record.getValue() != null) {
                    values.add(dnsName(record.getValue().replace("\"", "")));
                }
            }
        }
        return values;
    }

    private static String dnsName(String name) {
        String trimmed = name.strip().toLowerCase(Locale.ROOT);
        return trimmed.endsWith(".") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    /**
     * VerifyDnsConfiguration: whether {@code domain}, or each of the tenant's domains when it is null, points at the
     * routing endpoint of the tenant's connection group in Floci's public Route 53 DNS. A CNAME naming the endpoint,
     * or an A or AAAA alias record targeting it, is {@code valid-configuration}. Any other answer of the zone Floci's
     * DNS server is authoritative for, a missing record included, is {@code invalid-configuration}. A name no zone
     * answers for is {@code unknown-configuration}, which is what AWS answers for a domain no DNS knows.
     */
    public List<DnsConfiguration> verifyDnsConfiguration(String identifier, String domain) {
        DistributionTenant tenant = getDistributionTenant(identifier);
        List<String> verified = tenant.getDomains() == null ? List.of() : tenant.getDomains();
        if (domain != null) {
            verified = verified.stream().filter(held -> held.equalsIgnoreCase(domain)).toList();
            if (verified.isEmpty()) {
                throw new AwsException("InvalidArgument", DOMAIN_NOT_ON_TENANT, 400);
            }
        }
        String routingEndpoint = getConnectionGroup(tenant.getConnectionGroupId()).getRoutingEndpoint();
        return verified.stream().map(name -> dnsConfiguration(name, routingEndpoint)).toList();
    }

    private DnsConfiguration dnsConfiguration(String domain, String routingEndpoint) {
        if (route53 == null || routingEndpoint == null || !route53.hasAuthoritativePublicZone(domain)) {
            return new DnsConfiguration(domain, "unknown-configuration", DNS_UNKNOWN_REASON);
        }
        String target = dnsName(routingEndpoint);
        boolean routed = cnameNames(domain, target);
        for (String type : List.of("A", "AAAA")) {
            for (ResourceRecordSet alias : route53.publicRecordSets(domain, type)) {
                routed |= alias.getAliasTarget() != null && alias.getAliasTarget().getDnsName() != null
                        && dnsName(alias.getAliasTarget().getDnsName()).equals(target);
            }
        }
        return routed ? new DnsConfiguration(domain, "valid-configuration", null)
                : new DnsConfiguration(domain, "invalid-configuration", DNS_INVALID_REASON);
    }

    /**
     * ListDomainConflicts: the distribution aliases and tenant domains, in every account of the validation resource's
     * partition, that overlap {@code domain}: the same name, a wildcard that covers it, or a name its wildcard covers.
     * Exactly one validation resource is named, and it must carry a certificate (its own, its distribution's or an
     * issued managed one), which AWS checks before the domain. IDs and account IDs come back with their first half
     * hidden, as AWS shows them.
     */
    public synchronized List<DomainConflict> listDomainConflicts(String domain, String distributionId,
                                                                 String tenantId, String marker, int maxItems) {
        if ((distributionId == null) == (tenantId == null)) {
            throw new AwsException("InvalidArgument", "An argument is invalid.", 400);
        }
        String partition;
        boolean certified;
        if (tenantId != null) {
            DistributionTenant tenant = getDistributionTenant(tenantId);
            partition = partitionOf(tenant.getArn());
            certified = tenantHasCertificate(tenant);
        } else {
            Distribution distribution = distStore.get(distributionId).orElseThrow(() ->
                    new AwsException("EntityNotFound", "The specified distribution does not exist.", 404));
            partition = partitionOf(distribution.getArn());
            certified = distributionHasCertificate(distribution);
        }
        if (!certified) {
            throw new AwsException("InvalidArgument", NO_CERTIFICATE, 400);
        }
        if (domain == null || domain.isBlank()) {
            throw new AwsException("InvalidArgument", "The Domain specified is not valid.", 400);
        }
        List<DomainConflict> conflicts = new ArrayList<>();
        for (AccountAwareStorageBackend.AccountEntry<Distribution> entry : distStore.scanAllAccountEntries(k -> true)) {
            if (!partition.equals(partitionOf(entry.value().getArn()))) {
                continue;
            }
            DistributionConfig config = entry.value().getConfig();
            for (String alias : config == null || config.getAliases() == null ? List.<String>of()
                    : config.getAliases()) {
                if (domainsOverlap(domain, alias)) {
                    conflicts.add(new DomainConflict(alias, "distribution", entry.value().getId(), entry.accountId()));
                }
            }
        }
        for (AccountAwareStorageBackend.AccountEntry<DistributionTenant> entry
                : tenantStore.scanAllAccountEntries(k -> true)) {
            if (!partition.equals(partitionOf(entry.value().getArn()))) {
                continue;
            }
            List<String> domains = entry.value().getDomains();
            for (String held : domains == null ? List.<String>of() : domains) {
                if (domainsOverlap(domain, held)) {
                    conflicts.add(new DomainConflict(held, "distribution-tenant", entry.value().getId(),
                            entry.accountId()));
                }
            }
        }
        conflicts.sort(Comparator.comparing(DomainConflict::domain, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(DomainConflict::resourceType)
                .thenComparing(DomainConflict::resourceId)
                .thenComparing(DomainConflict::accountId));
        List<DomainConflict> shown = conflicts.stream()
                .map(conflict -> new DomainConflict(conflict.domain(), conflict.resourceType(),
                        halfHidden(conflict.resourceId()), halfHidden(conflict.accountId())))
                .toList();
        return paginate(shown, marker, maxItems, DomainConflict::marker);
    }

    /** The partition a stored resource was created in, read from its ARN, or the request's for a record without one. */
    private String partitionOf(String arn) {
        return AwsArnUtils.partitionOrDefault(arn, regionResolver.getPartition());
    }

    private boolean tenantHasCertificate(DistributionTenant tenant) {
        syncManagedCertificate(tenant);
        if (tenant.getCustomizations() != null && tenant.getCustomizations().getCertificateArn() != null) {
            return true;
        }
        // A pending managed certificate does not count yet: AWS refused a tenant holding only that.
        if (tenant.getManagedCertificateArn() != null && "issued".equals(tenant.getManagedCertificateStatus())) {
            return true;
        }
        return distributionHasCertificate(distStore.get(tenant.getDistributionId()).orElse(null));
    }

    /**
     * Whether a distribution names a certificate of its own. The default CloudFront certificate doesn't count: AWS
     * refused a distribution created without a {@code ViewerCertificate}, which is on that certificate.
     */
    private static boolean distributionHasCertificate(Distribution distribution) {
        return distribution != null && (acmCertificateArn(distribution.getConfig()) != null
                || iamCertificateId(distribution.getConfig()) != null);
    }

    /** Whether two domains claim a name in common: equal, or one a wildcard that covers the other. */
    private static boolean domainsOverlap(String asked, String held) {
        return asked.equalsIgnoreCase(held) || wildcardAliasMatches(held, asked) || wildcardAliasMatches(asked, held);
    }

    /** {@code value} with its first half hidden, the way ListDomainConflicts shows resource and account IDs. */
    private static String halfHidden(String value) {
        int hidden = value.length() / 2;
        return "*".repeat(hidden) + value.substring(hidden);
    }

    /** The tenant holding {@code domain}, in {@link #TENANT_CLAIM_ORDER} when more than one claims it. */
    public synchronized DistributionTenant getDistributionTenantByDomain(String domain) {
        if (domain == null) {
            throw tenantNotFound();
        }
        List<DistributionTenant> claimants = new ArrayList<>();
        for (DistributionTenant tenant : tenantStore.scan(k -> true)) {
            if (containsIgnoreCase(tenant.getDomains(), domain)) {
                syncManagedCertificate(tenant);
                claimants.add(tenant);
            }
        }
        return claimants.stream().min(TENANT_CLAIM_ORDER).orElseThrow(CloudFrontService::tenantNotFound);
    }

    /**
     * A member the request omits keeps its stored value; one it carries replaces the stored one
     * ({@code Domains}, {@code Parameters} and {@code Customizations} wholesale). {@code Name} is
     * immutable and {@code Tags} change through TagResource, so neither is a parameter here.
     */
    public synchronized DistributionTenant updateDistributionTenant(String id, String ifMatch,
                                                                    String distributionId,
                                                                    List<String> domains,
                                                                    TenantCustomizations customizations,
                                                                    Map<String, String> parameters,
                                                                    String connectionGroupId,
                                                                    Boolean enabled) {
        return updateDistributionTenant(id, ifMatch, distributionId, domains, customizations, parameters,
                connectionGroupId, enabled, null);
    }

    /**
     * @param managedCertificate a {@code ManagedCertificateRequest}, which requests a new certificate for the
     *                           tenant's domains as they stand after the update; null keeps the current one
     */
    public synchronized DistributionTenant updateDistributionTenant(String id, String ifMatch,
                                                                    String distributionId,
                                                                    List<String> domains,
                                                                    TenantCustomizations customizations,
                                                                    Map<String, String> parameters,
                                                                    String connectionGroupId,
                                                                    Boolean enabled,
                                                                    ManagedCertificateRequest managedCertificate) {
        requireIfMatch(ifMatch);
        DistributionTenant tenant = requireDistributionTenant(id);
        syncManagedCertificate(tenant);
        if (!tenant.getEtag().equals(ifMatch)) {
            throw new AwsException("PreconditionFailed",
                    "The specified If-Match didn't match the ETag header.", 412);
        }
        if (domains != null) {
            requireTenantDomains(domains);
            ensureTenantDomainsAvailable(domains, id);
        }
        Distribution distribution;
        if (distributionId != null && !distributionId.isBlank()) {
            distribution = requireTenantOnlyDistribution(distributionId);
            // Naming the distribution the tenant already has, as a stack's update does, moves nothing.
            if (!distributionId.equals(tenant.getDistributionId())) {
                requireEnabledForANewTenant(distribution);
            }
        } else {
            distribution = distStore.get(tenant.getDistributionId()).orElse(null);
        }
        String groupId = connectionGroupId == null || connectionGroupId.isBlank() ? null
                : getConnectionGroup(connectionGroupId).getId();
        validateTenantCustomizations(customizations,
                tenant.getCustomizations() == null ? null : tenant.getCustomizations().getWebAclArn());
        validateTenantParameters(parameters);
        requireRequiredTenantParameters(distribution, parameters != null ? parameters : tenant.getParameters());
        List<String> certificateDomains = managedCertificateDomains(managedCertificate,
                domains != null ? domains : tenant.getDomains(),
                groupId != null ? groupId : tenant.getConnectionGroupId());
        // ACM may still refuse the request, so it goes before the first change to the stored tenant.
        Certificate certificate = requestManagedCertificate(managedCertificate, certificateDomains);
        if (distributionId != null && !distributionId.isBlank()) {
            tenant.setDistributionId(distributionId);
        }
        if (groupId != null) {
            tenant.setConnectionGroupId(groupId);
        }
        if (domains != null) {
            tenant.setDomains(new ArrayList<>(domains));
        }
        if (customizations != null) {
            tenant.setCustomizations(customizations);
        }
        if (parameters != null) {
            tenant.setParameters(parameters.isEmpty() ? null : new LinkedHashMap<>(parameters));
        }
        if (enabled != null) {
            tenant.setEnabled(enabled);
        }
        String priorArn = tenant.getManagedCertificateArn();
        ManagedCertificateRequest priorRequest = tenant.getManagedCertificateRequest();
        String priorStatus = tenant.getManagedCertificateStatus();
        recordManagedCertificate(tenant, managedCertificate, certificate);
        try {
            return saveTenantChange(tenant);
        } catch (RuntimeException e) {
            if (certificate != null) {
                // The tenant must stop naming the certificate first, or ACM refuses the delete as in use.
                tenant.setManagedCertificateArn(priorArn);
                tenant.setManagedCertificateRequest(priorRequest);
                tenant.setManagedCertificateStatus(priorStatus);
                releaseManagedCertificate(certificate, e);
            }
            throw e;
        }
    }

    public synchronized void deleteDistributionTenant(String id, String ifMatch) {
        DistributionTenant tenant = requireTenantForWrite(id, ifMatch);
        if (Boolean.TRUE.equals(tenant.getEnabled())) {
            throw new AwsException("ResourceNotDisabled",
                    "You must disable the distribution tenant before you can delete it.", 409);
        }
        tenantStore.delete(id);
        tenantInvalidationStore.delete(id);
        tagStore.delete(tenant.getArn());
    }

    /**
     * Sets {@code webAclArn} as the tenant's web ACL override, which GetDistributionTenant then reads back as
     * {@code Customizations.WebAcl}. The checks run in the order AWS answers them: the Id's shape, the If-Match
     * header, the tenant, its ETag, then the web ACL.
     */
    public synchronized DistributionTenant associateDistributionTenantWebAcl(String id, String webAclArn,
                                                                             String ifMatch) {
        DistributionTenant tenant = requireTenantForWrite(id, ifMatch);
        requireValidWebAcl(webAclArn);
        TenantCustomizations customizations = tenant.getCustomizations() == null
                ? new TenantCustomizations() : tenant.getCustomizations();
        customizations.setWebAclAction("override");
        customizations.setWebAclArn(webAclArn);
        tenant.setCustomizations(customizations);
        return saveTenantChange(tenant);
    }

    /**
     * Removes the tenant's web ACL override. A tenant with no web ACL is left as it is and the call still
     * succeeds, as AWS answers it; a {@code disable} customization names no web ACL, so it stays.
     */
    public synchronized DistributionTenant disassociateDistributionTenantWebAcl(String id, String ifMatch) {
        DistributionTenant tenant = requireTenantForWrite(id, ifMatch);
        TenantCustomizations customizations = tenant.getCustomizations();
        if (customizations == null || customizations.getWebAclArn() == null) {
            return tenant;
        }
        customizations.setWebAclAction(null);
        customizations.setWebAclArn(null);
        tenant.setCustomizations(customizations.isEmpty() ? null : customizations);
        return saveTenantChange(tenant);
    }

    private DistributionTenant saveTenantChange(DistributionTenant tenant) {
        tenant.setLastModifiedTime(Instant.now());
        tenant.setEtag("E" + randomIdSuffix(12));
        tenantStore.put(tenant.getId(), tenant);
        return tenant;
    }

    /**
     * The tenant a write guarded by If-Match acts on, checked in the order AWS answers Delete and the web ACL
     * calls.
     */
    private DistributionTenant requireTenantForWrite(String id, String ifMatch) {
        requireTenantIdFormat(id);
        requireIfMatch(ifMatch);
        DistributionTenant tenant = requireDistributionTenant(id);
        syncManagedCertificate(tenant);
        if (!tenant.getEtag().equals(ifMatch)) {
            throw new AwsException("PreconditionFailed",
                    "Your request is missing requirements for this operation. Update your request and try again.",
                    412);
        }
        return tenant;
    }

    private void requireTenantIdFormat(String id) {
        if (!wellFormedOrStoredTenantId(id)) {
            throw new AwsException("InvalidArgument", "Id format is invalid", 400);
        }
    }

    /**
     * Whether {@code id} has the shape of a tenant Id, or names a tenant stored before Floci issued Ids of that
     * shape, which stays reachable.
     */
    private boolean wellFormedOrStoredTenantId(String id) {
        return id != null && (TENANT_ID.matcher(id).matches() || tenantStore.get(id).isPresent());
    }

    /**
     * A web ACL a tenant uses must be a {@code CLOUDFRONT}-scope web ACL of the account that exists. AWS refuses
     * any other ARN, a {@code REGIONAL} web ACL's included, with InvalidArgument.
     */
    private void requireValidWebAcl(String webAclArn) {
        if (webAclArn == null || webAclArn.isBlank()
                || wafV2 != null && !wafV2.cloudFrontWebAclExists(webAclArn)) {
            throw new AwsException("InvalidArgument", INVALID_WEB_ACL, 400);
        }
    }

    public synchronized List<DistributionTenant> listDistributionTenants(String marker, int maxItems,
                                                            String distributionIdFilter,
                                                            String connectionGroupIdFilter) {
        List<DistributionTenant> all = new ArrayList<>(tenantStore.scan(k -> true));
        all.removeIf(tenant -> distributionIdFilter != null
                && !distributionIdFilter.equals(tenant.getDistributionId()));
        all.removeIf(tenant -> connectionGroupIdFilter != null
                && !connectionGroupIdFilter.equals(tenant.getConnectionGroupId()));
        all.sort((a, b) -> a.getName().compareTo(b.getName()));
        return syncManagedCertificates(paginate(all, marker, maxItems, DistributionTenant::getName));
    }

    /** AWS: "You must specify either the CertificateArn parameter or WebACLArn parameter, but not both". */
    public synchronized List<DistributionTenant> listDistributionTenantsByCustomization(String marker, int maxItems,
                                                                           String webAclArn,
                                                                           String certificateArn) {
        boolean byWebAcl = webAclArn != null && !webAclArn.isBlank();
        boolean byCertificate = certificateArn != null && !certificateArn.isBlank();
        if (byWebAcl == byCertificate) {
            throw new AwsException("InvalidArgument",
                    "You must specify either WebACLArn or CertificateArn, but not both.", 400);
        }
        List<DistributionTenant> all = new ArrayList<>(tenantStore.scan(k -> true));
        all.removeIf(tenant -> {
            TenantCustomizations customizations = tenant.getCustomizations();
            if (customizations == null) {
                return true;
            }
            return byWebAcl ? !webAclArn.equals(customizations.getWebAclArn())
                    : !certificateArn.equals(customizations.getCertificateArn());
        });
        all.sort((a, b) -> a.getName().compareTo(b.getName()));
        return syncManagedCertificates(paginate(all, marker, maxItems, DistributionTenant::getName));
    }

    /** A page of tenants, each with its managed certificate's current status recorded. */
    private List<DistributionTenant> syncManagedCertificates(List<DistributionTenant> page) {
        page.forEach(this::syncManagedCertificate);
        return page;
    }

    private DistributionTenant requireDistributionTenant(String id) {
        DistributionTenant tenant = id == null ? null : tenantStore.get(id).orElse(null);
        if (tenant == null) {
            throw tenantNotFound();
        }
        return tenant;
    }

    private static AwsException tenantNotFound() {
        return new AwsException("EntityNotFound", "The specified distribution tenant doesn't exist.", 404);
    }

    /**
     * Only a multi-tenant distribution ({@code ConnectionMode: tenant-only}) can have tenants.
     * The API declares no code for a standard distribution, so Floci reads it as
     * {@code InvalidArgument}; a distribution that does not exist is {@code EntityNotFound}.
     */
    private Distribution requireTenantOnlyDistribution(String distributionId) {
        Distribution dist = distributionId == null || distributionId.isBlank() ? null
                : distStore.get(distributionId).orElse(null);
        if (dist == null) {
            throw new AwsException("EntityNotFound", "The specified distribution does not exist.", 404);
        }
        if (!"tenant-only".equals(effectiveConnectionMode(dist))) {
            throw new AwsException("InvalidArgument",
                    "The distribution " + distributionId + " is not a multi-tenant distribution.", 400);
        }
        return dist;
    }

    /**
     * A disabled distribution takes no new tenant until it is enabled: AWS answers {@code InvalidAssociation} before
     * it looks at the tenant's parameters. A tenant it already has keeps it, and can still be updated.
     */
    private static void requireEnabledForANewTenant(Distribution distribution) {
        if (!distribution.getConfig().isEnabled()) {
            throw new AwsException("InvalidAssociation", "The specified multi-tenant distribution is disabled.", 409);
        }
    }

    /**
     * A tenant gives a value for each parameter its distribution's {@code TenantConfig} marks required, as AWS
     * refuses a tenant that leaves one out. On an update the check reads the tenant as the update leaves it.
     */
    private static void requireRequiredTenantParameters(Distribution distribution, Map<String, String> parameters) {
        for (DistributionConfig.ParameterDefinition definition
                : parameterDefinitions(distribution == null ? null : distribution.getConfig())) {
            DistributionConfig.StringSchema schema = stringSchema(definition);
            if (schema != null && Boolean.TRUE.equals(schema.getRequired())
                    && (parameters == null || !parameters.containsKey(definition.getName()))) {
                throw new AwsException("InvalidArgument", "A parameter referenced in the multi-tenant distribution "
                        + "configuration is missing. Specify the parameter and try again.", 400);
            }
        }
    }

    private static void requireTenantName(String name) {
        if (name == null || !TENANT_NAME.matcher(name).matches()) {
            throw new AwsException("InvalidArgument", "The Name specified is not valid.", 400);
        }
    }

    private static void requireTenantDomains(List<String> domains) {
        if (domains == null || domains.isEmpty()) {
            throw new AwsException("InvalidArgument", "At least one domain must be specified.", 400);
        }
        if (domains.size() > TENANT_MAX_DOMAINS) {
            throw new AwsException("EntityLimitExceeded",
                    "A distribution tenant can have up to " + TENANT_MAX_DOMAINS + " domains.", 400);
        }
        Set<String> seen = new HashSet<>();
        for (String domain : domains) {
            if (domain == null || domain.isBlank()) {
                throw new AwsException("InvalidArgument", "The Domain specified is not valid.", 400);
            }
            if (!seen.add(domain.toLowerCase(Locale.ROOT))) {
                throw new AwsException("InvalidArgument",
                        "The domain " + domain + " is specified more than once.", 400);
            }
        }
    }

    /** A domain belongs to one tenant or one distribution alias; the check is case-insensitive. */
    private void ensureTenantDomainsAvailable(List<String> domains, String currentTenantId) {
        for (String domain : domains) {
            if (tenantHoldsDomain(domain, currentTenantId, false)) {
                throw domainTaken();
            }
        }
        for (Distribution dist : distStore.scan(k -> true)) {
            if (dist.getConfig() == null) {
                continue;
            }
            for (String domain : domains) {
                if (containsIgnoreCase(dist.getConfig().getAliases(), domain)) {
                    throw domainTaken();
                }
            }
        }
    }

    private boolean tenantHoldsDomain(String domain) {
        return tenantHoldsDomain(domain, null, true);
    }

    /**
     * @param pendingClaimsHold whether a tenant whose managed certificate is not issued yet holds its domains. Against
     *                          another tenant it does not: AWS lets a second tenant claim such a domain too.
     */
    private boolean tenantHoldsDomain(String domain, String exceptTenantId, boolean pendingClaimsHold) {
        for (DistributionTenant tenant : tenantStore.scan(k -> true)) {
            if (tenant.getId().equals(exceptTenantId) || !containsIgnoreCase(tenant.getDomains(), domain)) {
                continue;
            }
            if (pendingClaimsHold) {
                return true;
            }
            syncManagedCertificate(tenant);
            if (!tenant.awaitsManagedCertificate()) {
                return true;
            }
        }
        return false;
    }

    private static AwsException domainTaken() {
        return new AwsException("CNAMEAlreadyExists",
                "One or more of the CNAMEs you provided are already associated with a different resource.", 409);
    }

    private static boolean containsIgnoreCase(List<String> values, String candidate) {
        if (values == null) {
            return false;
        }
        for (String value : values) {
            if (candidate != null && candidate.equalsIgnoreCase(value)) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@code keptWebAclArn} is the web ACL the tenant already uses, which is not checked again: WAFv2 lets that web
     * ACL be deleted, and an update that sends the stored customizations back unchanged still goes through.
     */
    private void validateTenantCustomizations(TenantCustomizations customizations, String keptWebAclArn) {
        if (customizations == null) {
            return;
        }
        if (customizations.getWebAclArn() != null && customizations.getWebAclAction() == null) {
            throw new AwsException("InvalidArgument", "The WebAcl Action must be specified.", 400);
        }
        if (customizations.getWebAclAction() != null
                && !TENANT_WEB_ACL_ACTIONS.contains(customizations.getWebAclAction())) {
            throw new AwsException("InvalidArgument", "The WebAcl Action specified is not valid.", 400);
        }
        if (customizations.getWebAclArn() != null && !customizations.getWebAclArn().equals(keptWebAclArn)) {
            requireValidWebAcl(customizations.getWebAclArn());
        }
        if (customizations.getGeoRestrictionType() != null
                && !TENANT_GEO_RESTRICTION_TYPES.contains(customizations.getGeoRestrictionType())) {
            throw new AwsException("InvalidArgument", "The GeoRestrictions RestrictionType is not valid.", 400);
        }
    }

    private static void validateTenantParameters(Map<String, String> parameters) {
        if (parameters == null) {
            return;
        }
        for (Map.Entry<String, String> parameter : parameters.entrySet()) {
            String value = parameter.getValue();
            if (parameter.getKey() == null || !TENANT_PARAMETER_NAME.matcher(parameter.getKey()).matches()
                    || value == null || value.isEmpty() || value.length() > TENANT_PARAMETER_VALUE_MAX_LENGTH) {
                throw new AwsException("InvalidArgument",
                        "The Parameter " + parameter.getKey() + " is not valid.", 400);
            }
        }
    }

    // ── Invalidations ─────────────────────────────────────────────────────────

    public synchronized Invalidation createInvalidation(String distributionId, Supplier<Invalidation> readBatch) {
        getDistribution(distributionId);
        return appendInvalidation(invalidationStore, distributionId, readBatch.get());
    }

    /**
     * Records {@code inv} under {@code key}, unless the key already holds a batch with its CallerReference. AWS
     * answers a replay of the same paths with the original invalidation, and the reference with other paths with
     * InvalidArgument; a reference is only compared within one distribution or tenant.
     */
    private static Invalidation appendInvalidation(StorageBackend<String, List<Invalidation>> store, String key,
                                                   Invalidation inv) {
        for (Invalidation existing : store.get(key).orElse(List.of())) {
            if (Objects.equals(existing.getCallerReference(), inv.getCallerReference())) {
                if (pathSet(existing).equals(pathSet(inv))) {
                    return existing;
                }
                throw new AwsException("InvalidArgument", "Your request contains a caller reference that was used "
                        + "for a previous invalidation batch for the same distribution.", 400);
            }
        }
        inv.setId(generateInvalidationId());
        inv.setStatus("Completed");
        inv.setCreateTime(Instant.now());
        List<Invalidation> list = new ArrayList<>(store.get(key).orElse(new ArrayList<>()));
        list.add(inv);
        store.put(key, list);
        return inv;
    }

    public Invalidation getInvalidation(String distributionId, String invId) {
        getDistribution(distributionId);
        List<Invalidation> list = invalidationStore.get(distributionId).orElse(List.of());
        return list.stream()
                .filter(i -> i.getId().equals(invId))
                .findFirst()
                .orElseThrow(() -> new AwsException("NoSuchInvalidation",
                        "The specified invalidation does not exist.", 404));
    }

    public List<Invalidation> listInvalidations(String distributionId, String marker, int maxItems) {
        getDistribution(distributionId);
        List<Invalidation> all = new ArrayList<>(
                invalidationStore.get(distributionId).orElse(List.of()));
        return paginate(all, marker, maxItems, Invalidation::getId);
    }

    // ── Distribution tenant invalidations ─────────────────────────────────────

    private static Set<String> pathSet(Invalidation inv) {
        return inv.getPaths() == null ? Set.of() : new HashSet<>(inv.getPaths());
    }

    /**
     * Checks in the order AWS answers: the tenant Id format, then the batch {@code readBatch} parses, then whether
     * the tenant exists.
     */
    public synchronized Invalidation createInvalidationForDistributionTenant(String tenantId,
                                                                             Supplier<Invalidation> readBatch) {
        requireTenantIdFormat(tenantId);
        Invalidation inv = readBatch.get();
        requireDistributionTenant(tenantId);
        return appendInvalidation(tenantInvalidationStore, tenantId, inv);
    }

    /**
     * AWS answers an Id not shaped like a tenant's, and an invalidation the tenant does not have, with
     * EntityNotFound, as recorded GetInvalidationForDistributionTenant answers show.
     */
    public Invalidation getInvalidationForDistributionTenant(String tenantId, String invId) {
        if (!wellFormedOrStoredTenantId(tenantId)) {
            throw new AwsException("EntityNotFound", "DistributionTenantId format is invalid", 404);
        }
        requireDistributionTenant(tenantId);
        return tenantInvalidationStore.get(tenantId).orElse(List.of()).stream()
                .filter(i -> i.getId().equals(invId))
                .findFirst()
                .orElseThrow(() -> new AwsException("EntityNotFound",
                        "The specified invalidation does not exist.", 404));
    }

    /** The tenant's invalidations, most recent first, the order AWS lists them in. */
    public List<Invalidation> listInvalidationsForDistributionTenant(String tenantId, String marker, int maxItems) {
        requireDistributionTenant(tenantId);
        List<Invalidation> all = new ArrayList<>(
                tenantInvalidationStore.get(tenantId).orElse(List.of()).reversed());
        return paginate(all, marker, maxItems, Invalidation::getId);
    }

    // ── Cache Policies ────────────────────────────────────────────────────────

    public synchronized CachePolicy createCachePolicy(CachePolicy policy) {
        policy.setId(UUID.randomUUID().toString());
        policy.setEtag(UUID.randomUUID().toString());
        policy.setLastModifiedTime(Instant.now());
        cachePolicyStore.put(policy.getId(), policy);
        return policy;
    }

    public CachePolicy getCachePolicy(String id) {
        return cachePolicyStore.get(id)
                .or(() -> Optional.ofNullable(MANAGED_CACHE_POLICIES.get(id)))
                .orElseThrow(() -> new AwsException("NoSuchCachePolicy",
                        "The specified cache policy does not exist.", 404));
    }

    public synchronized CachePolicy updateCachePolicy(String id, String ifMatch, CachePolicy updated) {
        CachePolicy existing = getCachePolicy(id);
        if (isManagedCachePolicy(id)) {
            throw CloudFrontErrors.illegalPolicyUpdate();
        }
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
        updated.setId(id);
        updated.setEtag(UUID.randomUUID().toString());
        updated.setLastModifiedTime(Instant.now());
        cachePolicyStore.put(id, updated);
        return updated;
    }

    public synchronized void deleteCachePolicy(String id, String ifMatch) {
        CachePolicy existing = getCachePolicy(id);
        if (isManagedCachePolicy(id)) {
            throw CloudFrontErrors.illegalPolicyDelete();
        }
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
        if (isCachePolicyInUse(id)) {
            throw new AwsException("CachePolicyInUse",
                    "Cannot delete the cache policy because it is attached to one or more cache behaviors.",
                    409);
        }
        cachePolicyStore.delete(id);
    }

    public List<CachePolicy> listCachePolicies(String marker, int maxItems) {
        return listCachePolicies(marker, maxItems, null);
    }

    /**
     * Lists custom and AWS managed cache policies; {@code type} narrows the list to the AWS
     * lowercase {@code managed} or {@code custom} value.
     */
    public List<CachePolicy> listCachePolicies(String marker, int maxItems, String type) {
        List<CachePolicy> all = mergeCustomAndManaged(type, "Cache policy",
                cachePolicyStore.scan(k -> true), MANAGED_CACHE_POLICIES.values(),
                CachePolicy::getName, CachePolicy::getId);
        return paginate(all, marker, maxItems, CachePolicy::getId);
    }

    static boolean isManagedCachePolicy(String id) {
        return MANAGED_CACHE_POLICIES.containsKey(id);
    }

    // ── Origin Request Policies ───────────────────────────────────────────────

    public synchronized OriginRequestPolicy createOriginRequestPolicy(OriginRequestPolicy policy) {
        policy.setId(UUID.randomUUID().toString());
        policy.setEtag(UUID.randomUUID().toString());
        policy.setLastModifiedTime(Instant.now());
        orpStore.put(policy.getId(), policy);
        return policy;
    }

    public OriginRequestPolicy getOriginRequestPolicy(String id) {
        return orpStore.get(id)
                .or(() -> Optional.ofNullable(MANAGED_ORIGIN_REQUEST_POLICIES.get(id)))
                .orElseThrow(() -> new AwsException("NoSuchOriginRequestPolicy",
                        "The specified origin request policy does not exist.", 404));
    }

    public synchronized OriginRequestPolicy updateOriginRequestPolicy(String id, String ifMatch,
                                                                       OriginRequestPolicy updated) {
        OriginRequestPolicy existing = getOriginRequestPolicy(id);
        if (isManagedOriginRequestPolicy(id)) {
            throw CloudFrontErrors.illegalPolicyUpdate();
        }
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
        updated.setId(id);
        updated.setEtag(UUID.randomUUID().toString());
        updated.setLastModifiedTime(Instant.now());
        orpStore.put(id, updated);
        return updated;
    }

    public synchronized void deleteOriginRequestPolicy(String id, String ifMatch) {
        OriginRequestPolicy existing = getOriginRequestPolicy(id);
        if (isManagedOriginRequestPolicy(id)) {
            throw CloudFrontErrors.illegalPolicyDelete();
        }
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
        if (isOriginRequestPolicyInUse(id)) {
            throw new AwsException("OriginRequestPolicyInUse",
                    "Cannot delete the origin request policy because it is attached to one or more cache behaviors.",
                    409);
        }
        orpStore.delete(id);
    }

    public List<OriginRequestPolicy> listOriginRequestPolicies(String marker, int maxItems) {
        return listOriginRequestPolicies(marker, maxItems, null);
    }

    /**
     * Lists custom and AWS managed origin request policies; {@code type} narrows the list to the
     * AWS lowercase {@code managed} or {@code custom} value.
     */
    public List<OriginRequestPolicy> listOriginRequestPolicies(String marker, int maxItems, String type) {
        List<OriginRequestPolicy> all = mergeCustomAndManaged(type, "Origin request policy",
                orpStore.scan(k -> true), MANAGED_ORIGIN_REQUEST_POLICIES.values(),
                OriginRequestPolicy::getName, OriginRequestPolicy::getId);
        return paginate(all, marker, maxItems, OriginRequestPolicy::getId);
    }

    static boolean isManagedOriginRequestPolicy(String id) {
        return MANAGED_ORIGIN_REQUEST_POLICIES.containsKey(id);
    }

    // ── Response Headers Policies ─────────────────────────────────────────────

    public synchronized ResponseHeadersPolicy createResponseHeadersPolicy(ResponseHeadersPolicy policy) {
        ResponseHeadersPolicyValidator.validate(policy);
        ensureResponseHeadersPolicyNameAvailable(policy.getName(), null);
        if (rhpStore.scan(k -> true).size() >= MAX_CUSTOM_RESPONSE_HEADERS_POLICIES) {
            throw new AwsException("TooManyResponseHeadersPolicies",
                    "The maximum number of response headers policies has been reached.", 400);
        }
        policy.setId(UUID.randomUUID().toString());
        policy.setEtag(UUID.randomUUID().toString());
        policy.setLastModifiedTime(Instant.now());
        rhpStore.put(policy.getId(), policy);
        return policy;
    }

    public ResponseHeadersPolicy getResponseHeadersPolicy(String id) {
        return rhpStore.get(id)
                .or(() -> Optional.ofNullable(MANAGED_RESPONSE_HEADERS_POLICIES.get(id)))
                .orElseThrow(() -> CloudFrontErrors.noSuchResponseHeadersPolicy(id));
    }

    public synchronized ResponseHeadersPolicy updateResponseHeadersPolicy(String id, String ifMatch,
                                                                           ResponseHeadersPolicy updated) {
        ResponseHeadersPolicy existing = getResponseHeadersPolicy(id);
        rejectManagedResponseHeadersPolicyUpdate(id);
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("PreconditionFailed",
                    "The precondition in one or more of the request-header fields evaluated to false.", 412);
        }
        ResponseHeadersPolicyValidator.validate(updated);
        ensureResponseHeadersPolicyNameAvailable(updated.getName(), id);
        updated.setId(id);
        updated.setEtag(UUID.randomUUID().toString());
        updated.setLastModifiedTime(Instant.now());
        rhpStore.put(id, updated);
        return updated;
    }

    public synchronized void deleteResponseHeadersPolicy(String id, String ifMatch) {
        ResponseHeadersPolicy existing = getResponseHeadersPolicy(id);
        rejectManagedResponseHeadersPolicyDelete(id);
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("PreconditionFailed",
                    "The precondition in one or more of the request-header fields evaluated to false.", 412);
        }
        if (isResponseHeadersPolicyInUse(id)) {
            throw new AwsException("ResponseHeadersPolicyInUse",
                    "The response headers policy is attached to one or more distributions.", 409);
        }
        rhpStore.delete(id);
    }

    public List<ResponseHeadersPolicy> listResponseHeadersPolicies(String marker, int maxItems) {
        return listResponseHeadersPolicies(marker, maxItems, null);
    }

    public List<ResponseHeadersPolicy> listResponseHeadersPolicies(
            String marker, int maxItems, String type) {
        List<ResponseHeadersPolicy> all = mergeCustomAndManaged(type, "Response headers policy",
                rhpStore.scan(k -> true), MANAGED_RESPONSE_HEADERS_POLICIES.values(),
                ResponseHeadersPolicy::getName, ResponseHeadersPolicy::getId);
        if (marker != null && !marker.isEmpty()) {
            int idx = -1;
            for (int i = 0; i < all.size(); i++) {
                if (all.get(i).getId().equals(marker)) {
                    idx = i + 1;
                    break;
                }
            }
            if (idx < 0) {
                throw new AwsException("InvalidArgument",
                        "The specified marker is invalid.", 400);
            }
            all = all.subList(idx, all.size());
        }
        if (maxItems > 0 && all.size() > maxItems) {
            return all.subList(0, maxItems);
        }
        return all;
    }

    static boolean isManagedResponseHeadersPolicy(String id) {
        return MANAGED_RESPONSE_HEADERS_POLICIES.containsKey(id);
    }

    private void ensureResponseHeadersPolicyNameAvailable(String name, String excludedId) {
        boolean duplicateCustom = rhpStore.scan(k -> true).stream()
                .anyMatch(existing -> !existing.getId().equals(excludedId)
                        && name.equals(existing.getName()));
        boolean duplicateManaged = MANAGED_RESPONSE_HEADERS_POLICIES.values().stream()
                .anyMatch(existing -> name.equals(existing.getName()));
        if (duplicateCustom || duplicateManaged) {
            throw CloudFrontErrors.responseHeadersPolicyAlreadyExists();
        }
    }

    private static void rejectManagedResponseHeadersPolicyUpdate(String id) {
        if (isManagedResponseHeadersPolicy(id)) {
            throw CloudFrontErrors.illegalPolicyUpdate();
        }
    }

    private static void rejectManagedResponseHeadersPolicyDelete(String id) {
        if (isManagedResponseHeadersPolicy(id)) {
            throw CloudFrontErrors.illegalPolicyDelete();
        }
    }

    private void validateResponseHeadersPolicyReferences(
            DistributionConfig config, String excludedDistributionId) {
        if (config == null) {
            return;
        }
        Set<String> policyIds = new LinkedHashSet<>();
        if (config.getDefaultCacheBehavior() != null) {
            addResponseHeadersPolicyId(
                    policyIds,
                    config.getDefaultCacheBehavior().getResponseHeadersPolicyId());
        }
        if (config.getCacheBehaviors() != null) {
            config.getCacheBehaviors().forEach(behavior ->
                    addResponseHeadersPolicyId(
                            policyIds, behavior.getResponseHeadersPolicyId()));
        }
        for (String policyId : policyIds) {
            requireResponseHeadersPolicy(policyId);
            long associatedDistributions = distStore.scan(k -> true).stream()
                    .filter(distribution -> excludedDistributionId == null
                            || !excludedDistributionId.equals(distribution.getId()))
                    .filter(distribution -> usesResponseHeadersPolicy(
                            distribution.getConfig(), policyId))
                    .count();
            if (associatedDistributions
                    >= MAX_DISTRIBUTIONS_PER_RESPONSE_HEADERS_POLICY) {
                throw new AwsException(
                        "TooManyDistributionsAssociatedToResponseHeadersPolicy",
                        "The maximum number of distributions have been associated with the "
                                + "specified response headers policy.",
                        400);
            }
        }
    }

    private static void addResponseHeadersPolicyId(
            Set<String> policyIds, String policyId) {
        if (policyId != null && !policyId.isBlank()) {
            policyIds.add(policyId);
        }
    }

    private void requireResponseHeadersPolicy(String policyId) {
        if (policyId != null && !policyId.isBlank()) {
            rhpStore.get(policyId)
                    .or(() -> Optional.ofNullable(MANAGED_RESPONSE_HEADERS_POLICIES.get(policyId)))
                    .orElseThrow(CloudFrontErrors::noSuchResponseHeadersPolicy);
        }
    }

    private boolean isResponseHeadersPolicyInUse(String id) {
        return isAttachedToACacheBehavior(id,
                DefaultCacheBehavior::getResponseHeadersPolicyId, CacheBehavior::getResponseHeadersPolicyId);
    }

    /**
     * Kept as its own entry point for the per-distribution association count, which asks the
     * question of one config at a time and can be handed a distribution with none.
     */
    private static boolean usesResponseHeadersPolicy(DistributionConfig config, String id) {
        return config != null && usesPolicy(config, id,
                DefaultCacheBehavior::getResponseHeadersPolicyId, CacheBehavior::getResponseHeadersPolicyId);
    }

    private boolean isCachePolicyInUse(String id) {
        return isAttachedToACacheBehavior(id,
                DefaultCacheBehavior::getCachePolicyId, CacheBehavior::getCachePolicyId);
    }

    private boolean isOriginRequestPolicyInUse(String id) {
        return isAttachedToACacheBehavior(id,
                DefaultCacheBehavior::getOriginRequestPolicyId, CacheBehavior::getOriginRequestPolicyId);
    }

    /**
     * Whether any distribution attaches {@code id} to its default or one of its ordered cache
     * behaviors. Cache, origin request and response headers policies each hang off the same two
     * places, so the three in-use checks differ only in which id they read.
     */
    private boolean isAttachedToACacheBehavior(String id,
                                               Function<DefaultCacheBehavior, String> onDefault,
                                               Function<CacheBehavior, String> onOrdered) {
        return distStore.scan(k -> true).stream()
                .map(Distribution::getConfig)
                .filter(Objects::nonNull)
                .anyMatch(config -> usesPolicy(config, id, onDefault, onOrdered));
    }

    private static boolean usesPolicy(DistributionConfig config, String id,
                                      Function<DefaultCacheBehavior, String> onDefault,
                                      Function<CacheBehavior, String> onOrdered) {
        boolean defaultUsesPolicy = config.getDefaultCacheBehavior() != null
                && id.equals(onDefault.apply(config.getDefaultCacheBehavior()));
        boolean orderedUsesPolicy = config.getCacheBehaviors() != null
                && config.getCacheBehaviors().stream()
                        .anyMatch(behavior -> behavior != null && id.equals(onOrdered.apply(behavior)));
        return defaultUsesPolicy || orderedUsesPolicy;
    }

    private static Map<String, ResponseHeadersPolicy> managedResponseHeadersPolicies() {
        Map<String, Object> simpleCors = corsConfig(
                List.of("*"), List.of(), List.of(), List.of(), null);
        Map<String, Object> preflightCors = corsConfig(
                List.of("*"),
                List.of("GET", "HEAD", "PUT", "POST", "PATCH", "DELETE", "OPTIONS"),
                List.of(), List.of("*"), null);
        Map<String, Object> security = securityHeadersConfig();

        Map<String, ResponseHeadersPolicy> policies = new LinkedHashMap<>();
        policies.put(MANAGED_CORS_AND_SECURITY_POLICY_ID, managedResponseHeadersPolicy(
                MANAGED_CORS_AND_SECURITY_POLICY_ID, "Managed-CORS-and-SecurityHeadersPolicy",
                "Allows all origins for simple CORS requests, and adds security headers",
                Map.of("CorsConfig", simpleCors, "SecurityHeadersConfig", security)));
        policies.put(MANAGED_CORS_PREFLIGHT_POLICY_ID, managedResponseHeadersPolicy(
                MANAGED_CORS_PREFLIGHT_POLICY_ID, "Managed-CORS-With-Preflight",
                "Allows all origins for CORS requests, including preflight requests",
                Map.of("CorsConfig", preflightCors)));
        policies.put(MANAGED_CORS_PREFLIGHT_AND_SECURITY_POLICY_ID, managedResponseHeadersPolicy(
                MANAGED_CORS_PREFLIGHT_AND_SECURITY_POLICY_ID,
                "Managed-CORS-with-preflight-and-SecurityHeadersPolicy",
                "Allows all origins for CORS requests, including preflight requests, and adds security headers",
                Map.of("CorsConfig", preflightCors, "SecurityHeadersConfig", security)));
        policies.put(MANAGED_SECURITY_POLICY_ID, managedResponseHeadersPolicy(
                MANAGED_SECURITY_POLICY_ID, "Managed-SecurityHeadersPolicy",
                "Adds a set of security headers to every response",
                Map.of("SecurityHeadersConfig", security)));
        policies.put(MANAGED_SIMPLE_CORS_POLICY_ID, managedResponseHeadersPolicy(
                MANAGED_SIMPLE_CORS_POLICY_ID, "Managed-SimpleCORS",
                "Allows all origins for simple CORS requests",
                Map.of("CorsConfig", simpleCors)));
        return Map.copyOf(policies);
    }

    /**
     * The AWS managed origin request policies, with the IDs and settings the CloudFront Developer
     * Guide lists under "Use managed origin request policies".
     */
    private static Map<String, OriginRequestPolicy> managedOriginRequestPolicies() {
        Map<String, OriginRequestPolicy> policies = new LinkedHashMap<>();
        policies.put(MANAGED_ALL_VIEWER_ORIGIN_REQUEST_POLICY_ID, managedOriginRequestPolicy(
                MANAGED_ALL_VIEWER_ORIGIN_REQUEST_POLICY_ID, "Managed-AllViewer",
                "Includes all values (headers, cookies, and query strings) from the viewer request",
                selection("HeaderBehavior", "allViewer", "Headers", List.of()),
                selection("CookieBehavior", "all", "Cookies", List.of()),
                selection("QueryStringBehavior", "all", "QueryStrings", List.of())));
        policies.put(MANAGED_ALL_VIEWER_AND_CLOUDFRONT_HEADERS_ORIGIN_REQUEST_POLICY_ID,
                managedOriginRequestPolicy(
                        MANAGED_ALL_VIEWER_AND_CLOUDFRONT_HEADERS_ORIGIN_REQUEST_POLICY_ID,
                        "Managed-AllViewerAndCloudFrontHeaders-2022-06",
                        "Includes all values from the viewer request and all CloudFront headers "
                                + "released through June 2022",
                        selection("HeaderBehavior", "allViewerAndWhitelistCloudFront", "Headers",
                                List.of("CloudFront-Forwarded-Proto", "CloudFront-Is-Android-Viewer",
                                        "CloudFront-Is-Desktop-Viewer", "CloudFront-Is-IOS-Viewer",
                                        "CloudFront-Is-Mobile-Viewer", "CloudFront-Is-SmartTV-Viewer",
                                        "CloudFront-Is-Tablet-Viewer", "CloudFront-Viewer-Address",
                                        "CloudFront-Viewer-ASN", "CloudFront-Viewer-City",
                                        "CloudFront-Viewer-Country", "CloudFront-Viewer-Country-Name",
                                        "CloudFront-Viewer-Country-Region",
                                        "CloudFront-Viewer-Country-Region-Name",
                                        "CloudFront-Viewer-Http-Version", "CloudFront-Viewer-Latitude",
                                        "CloudFront-Viewer-Longitude", "CloudFront-Viewer-Metro-Code",
                                        "CloudFront-Viewer-Postal-Code", "CloudFront-Viewer-Time-Zone",
                                        "CloudFront-Viewer-TLS")),
                        selection("CookieBehavior", "all", "Cookies", List.of()),
                        selection("QueryStringBehavior", "all", "QueryStrings", List.of())));
        policies.put(MANAGED_ALL_VIEWER_EXCEPT_HOST_HEADER_ORIGIN_REQUEST_POLICY_ID,
                managedOriginRequestPolicy(
                        MANAGED_ALL_VIEWER_EXCEPT_HOST_HEADER_ORIGIN_REQUEST_POLICY_ID,
                        "Managed-AllViewerExceptHostHeader",
                        "Includes all values from the viewer request except the Host header",
                        selection("HeaderBehavior", "allExcept", "Headers", List.of("Host")),
                        selection("CookieBehavior", "all", "Cookies", List.of()),
                        selection("QueryStringBehavior", "all", "QueryStrings", List.of())));
        policies.put(MANAGED_CORS_CUSTOM_ORIGIN_ORIGIN_REQUEST_POLICY_ID, managedOriginRequestPolicy(
                MANAGED_CORS_CUSTOM_ORIGIN_ORIGIN_REQUEST_POLICY_ID, "Managed-CORS-CustomOrigin",
                "Includes the header that enables CORS requests when the origin is a custom origin",
                selection("HeaderBehavior", "whitelist", "Headers", List.of("Origin")),
                selection("CookieBehavior", "none", "Cookies", List.of()),
                selection("QueryStringBehavior", "none", "QueryStrings", List.of())));
        policies.put(MANAGED_CORS_S3_ORIGIN_ORIGIN_REQUEST_POLICY_ID, managedOriginRequestPolicy(
                MANAGED_CORS_S3_ORIGIN_ORIGIN_REQUEST_POLICY_ID, "Managed-CORS-S3Origin",
                "Includes the headers that enable CORS requests when the origin is an Amazon S3 bucket",
                selection("HeaderBehavior", "whitelist", "Headers", List.of(
                        "Origin", "Access-Control-Request-Headers", "Access-Control-Request-Method")),
                selection("CookieBehavior", "none", "Cookies", List.of()),
                selection("QueryStringBehavior", "none", "QueryStrings", List.of())));
        policies.put(MANAGED_MEDIATAILOR_ORIGIN_REQUEST_POLICY_ID, managedOriginRequestPolicy(
                MANAGED_MEDIATAILOR_ORIGIN_REQUEST_POLICY_ID,
                "Managed-Elemental-MediaTailor-PersonalizedManifests",
                "For use with an origin that is an AWS Elemental MediaTailor endpoint",
                selection("HeaderBehavior", "whitelist", "Headers", List.of(
                        "Origin", "Access-Control-Request-Headers", "Access-Control-Request-Method",
                        "User-Agent", "X-Forwarded-For")),
                selection("CookieBehavior", "none", "Cookies", List.of()),
                selection("QueryStringBehavior", "all", "QueryStrings", List.of())));
        policies.put(MANAGED_HOST_HEADER_ONLY_ORIGIN_REQUEST_POLICY_ID, managedOriginRequestPolicy(
                MANAGED_HOST_HEADER_ONLY_ORIGIN_REQUEST_POLICY_ID, "Managed-HostHeaderOnly",
                "Includes only the Host header from the viewer request",
                selection("HeaderBehavior", "whitelist", "Headers", List.of("Host")),
                selection("CookieBehavior", "none", "Cookies", List.of()),
                selection("QueryStringBehavior", "none", "QueryStrings", List.of())));
        policies.put(MANAGED_USER_AGENT_REFERER_ORIGIN_REQUEST_POLICY_ID, managedOriginRequestPolicy(
                MANAGED_USER_AGENT_REFERER_ORIGIN_REQUEST_POLICY_ID, "Managed-UserAgentRefererHeaders",
                "Includes only the User-Agent and Referer headers",
                selection("HeaderBehavior", "whitelist", "Headers", List.of("User-Agent", "Referer")),
                selection("CookieBehavior", "none", "Cookies", List.of()),
                selection("QueryStringBehavior", "none", "QueryStrings", List.of())));
        return Map.copyOf(policies);
    }

    /**
     * The AWS managed cache policies whose settings the CloudFront Developer Guide lists under
     * "Use managed cache policies". The four Amplify-only policies have no published settings and
     * are not modeled.
     */
    private static Map<String, CachePolicy> managedCachePolicies() {
        List<String> noHeaders = List.of();
        List<String> originOverrideHeaders = List.of(
                "Host", "Origin", "X-HTTP-Method-Override", "X-HTTP-Method", "X-Method-Override");
        Map<String, Object> noCookies = selection("CookieBehavior", "none", "Cookies", List.of());
        Map<String, Object> allCookies = selection("CookieBehavior", "all", "Cookies", List.of());
        Map<String, Object> noQueryStrings =
                selection("QueryStringBehavior", "none", "QueryStrings", List.of());
        Map<String, Object> allQueryStrings =
                selection("QueryStringBehavior", "all", "QueryStrings", List.of());
        Map<String, CachePolicy> policies = new LinkedHashMap<>();
        addManagedCachePolicy(policies, "2e54312d-136d-493c-8eb9-b001f22f67d2", "Managed-Amplify",
                2, 600, 2, true, true,
                headerSelection(List.of("Authorization", "CloudFront-Viewer-Country", "Host")),
                allCookies, allQueryStrings);
        addManagedCachePolicy(policies, "4135ea2d-6df8-44a3-9df3-4b5a84be39ad",
                "Managed-CachingDisabled", 0, 0, 0, false, false,
                headerSelection(noHeaders), noCookies, noQueryStrings);
        addManagedCachePolicy(policies, "658327ea-f89d-4fab-a63d-7e88639e58f6",
                "Managed-CachingOptimized", 1, 31536000, 86400, true, true,
                headerSelection(noHeaders), noCookies, noQueryStrings);
        addManagedCachePolicy(policies, "b2884449-e4de-46a7-ac36-70bc7f1ddd6d",
                "Managed-CachingOptimizedForUncompressedObjects", 1, 31536000, 86400, false, false,
                headerSelection(noHeaders), noCookies, noQueryStrings);
        addManagedCachePolicy(policies, "08627262-05a9-4f76-9ded-b50ca2e3a84f",
                "Managed-Elemental-MediaPackage", 0, 31536000, 86400, true, false,
                headerSelection(List.of("Origin")), noCookies,
                selection("QueryStringBehavior", "whitelist", "QueryStrings",
                        List.of("aws.manifestfilter", "start", "end", "m")));
        addManagedCachePolicy(policies, "83da9c7e-98b4-4e11-a168-04f0df8e2c65",
                "Managed-UseOriginCacheControlHeaders", 0, 31536000, 0, true, true,
                headerSelection(originOverrideHeaders), allCookies, noQueryStrings);
        addManagedCachePolicy(policies, "4cc15a8a-d715-48a4-82b8-cc0b614638fe",
                "Managed-UseOriginCacheControlHeaders-QueryStrings", 0, 31536000, 0, true, true,
                headerSelection(originOverrideHeaders), allCookies, allQueryStrings);
        return Map.copyOf(policies);
    }

    private static Map<String, Object> headerSelection(List<String> names) {
        return selection("HeaderBehavior", names.isEmpty() ? "none" : "whitelist", "Headers", names);
    }

    private static void addManagedCachePolicy(
            Map<String, CachePolicy> policies, String id, String name, long minTtl, long maxTtl,
            long defaultTtl, boolean gzip, boolean brotli, Map<String, Object> headers,
            Map<String, Object> cookies, Map<String, Object> queryStrings) {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("EnableAcceptEncodingGzip", Boolean.toString(gzip));
        parameters.put("EnableAcceptEncodingBrotli", Boolean.toString(brotli));
        parameters.put("HeadersConfig", headers);
        parameters.put("CookiesConfig", cookies);
        parameters.put("QueryStringsConfig", queryStrings);
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("MinTTL", Long.toString(minTtl));
        config.put("DefaultTTL", Long.toString(defaultTtl));
        config.put("MaxTTL", Long.toString(maxTtl));
        config.put("ParametersInCacheKeyAndForwardedToOrigin", Map.copyOf(parameters));
        CachePolicy policy = new CachePolicy();
        policy.setId(id);
        policy.setName(name);
        policy.setEtag(MANAGED_POLICY_ETAG);
        policy.setLastModifiedTime(Instant.EPOCH);
        policy.setConfig(Map.copyOf(config));
        policies.put(id, policy);
    }

    private static OriginRequestPolicy managedOriginRequestPolicy(
            String id, String name, String comment, Map<String, Object> headers,
            Map<String, Object> cookies, Map<String, Object> queryStrings) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("HeadersConfig", headers);
        config.put("CookiesConfig", cookies);
        config.put("QueryStringsConfig", queryStrings);
        OriginRequestPolicy policy = new OriginRequestPolicy();
        policy.setId(id);
        policy.setName(name);
        policy.setComment(comment);
        policy.setEtag(MANAGED_POLICY_ETAG);
        policy.setLastModifiedTime(Instant.EPOCH);
        policy.setConfig(Map.copyOf(config));
        return policy;
    }

    /** One policy selection block, in the shape {@link CloudFrontPolicyConfigCodec} stores. */
    private static Map<String, Object> selection(String behaviorKey, String behavior,
                                                 String listKey, List<String> names) {
        Map<String, Object> block = new LinkedHashMap<>();
        block.put(behaviorKey, behavior);
        if (!names.isEmpty()) {
            block.put(listKey, List.copyOf(names));
        }
        return Map.copyOf(block);
    }

    private static ResponseHeadersPolicy managedResponseHeadersPolicy(
            String id, String name, String comment, Map<String, Object> config) {
        ResponseHeadersPolicy policy = new ResponseHeadersPolicy();
        policy.setId(id);
        policy.setName(name);
        policy.setComment(comment);
        policy.setEtag(MANAGED_POLICY_ETAG);
        policy.setLastModifiedTime(Instant.EPOCH);
        policy.setConfig(config);
        return policy;
    }

    private static Map<String, Object> corsConfig(List<String> origins, List<String> methods,
                                                   List<String> headers, List<String> exposeHeaders,
                                                   Long maxAgeSeconds) {
        Map<String, Object> cors = new LinkedHashMap<>();
        cors.put("AccessControlAllowCredentials", "false");
        cors.put("AccessControlAllowHeaders", headers);
        cors.put("AccessControlAllowMethods", methods);
        cors.put("AccessControlAllowOrigins", origins);
        cors.put("AccessControlExposeHeaders", exposeHeaders);
        if (maxAgeSeconds != null) {
            cors.put("AccessControlMaxAgeSec", Long.toString(maxAgeSeconds));
        }
        cors.put("OriginOverride", "false");
        return Map.copyOf(cors);
    }

    private static Map<String, Object> securityHeadersConfig() {
        Map<String, Object> security = new LinkedHashMap<>();
        security.put("ContentTypeOptions", Map.of("Override", "true"));
        security.put("FrameOptions", Map.of("FrameOption", "SAMEORIGIN", "Override", "false"));
        security.put("ReferrerPolicy", Map.of(
                "ReferrerPolicy", "strict-origin-when-cross-origin", "Override", "false"));
        security.put("StrictTransportSecurity", Map.of(
                "AccessControlMaxAgeSec", "31536000", "Override", "false"));
        security.put("XSSProtection", Map.of(
                "Protection", "true", "ModeBlock", "true", "Override", "false"));
        return Map.copyOf(security);
    }

    // ── Origin Access Control ─────────────────────────────────────────────────

    public synchronized OriginAccessControl createOriginAccessControl(OriginAccessControl oac) {
        validateOriginAccessControl(oac);
        oac.setId(UUID.randomUUID().toString());
        oac.setEtag(UUID.randomUUID().toString());
        oac.setLastModifiedTime(Instant.now());
        oacStore.put(oac.getId(), oac);
        return oac;
    }

    public OriginAccessControl getOriginAccessControl(String id) {
        return oacStore.get(id).orElseThrow(() ->
                new AwsException("NoSuchOriginAccessControl",
                        "The specified origin access control does not exist.", 404));
    }

    public synchronized OriginAccessControl updateOriginAccessControl(String id, String ifMatch,
                                                                       OriginAccessControl updated) {
        OriginAccessControl existing = getOriginAccessControl(id);
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
        validateOriginAccessControl(updated);
        if (changesHowItSigns(existing, updated) && originAccessControlInUse(id)) {
            throw new AwsException("IllegalUpdate", "Cannot update origin type when associated to origins.", 400);
        }
        updated.setId(id);
        updated.setEtag(UUID.randomUUID().toString());
        updated.setLastModifiedTime(Instant.now());
        oacStore.put(id, updated);
        return updated;
    }

    public synchronized void deleteOriginAccessControl(String id, String ifMatch) {
        OriginAccessControl existing = getOriginAccessControl(id);
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
        if (originAccessControlInUse(id)) {
            throw CloudFrontErrors.originAccessControlInUse();
        }
        oacStore.delete(id);
    }

    public List<OriginAccessControl> listOriginAccessControls(String marker, int maxItems) {
        List<OriginAccessControl> all = new ArrayList<>(oacStore.scan(k -> true));
        all.sort((a, b) -> a.getName() != null && b.getName() != null
                ? a.getName().compareTo(b.getName()) : a.getId().compareTo(b.getId()));
        return paginate(all, marker, maxItems, OriginAccessControl::getId);
    }

    // ── Origin Access Identity (OAI) ──────────────────────────────────────────

    public synchronized CloudFrontOriginAccessIdentity createCloudFrontOriginAccessIdentity(
            CloudFrontOriginAccessIdentity oai) {
        for (CloudFrontOriginAccessIdentity existing : oaiStore.scan(k -> true)) {
            if (oai.getCallerReference() != null
                    && oai.getCallerReference().equals(existing.getCallerReference())) {
                throw CloudFrontErrors.cloudFrontOriginAccessIdentityAlreadyExists();
            }
        }
        oai.setId(generateDistributionId());
        oai.setS3CanonicalUserId(UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", ""));
        oai.setEtag(UUID.randomUUID().toString());
        oaiStore.put(oai.getId(), oai);
        return oai;
    }

    public CloudFrontOriginAccessIdentity getCloudFrontOriginAccessIdentity(String id) {
        return oaiStore.get(id).orElseThrow(CloudFrontErrors::noSuchCloudFrontOriginAccessIdentity);
    }

    /**
     * Whether an origin access identity of {@code id} exists in any account: the principal a bucket policy names one
     * by carries no account, and S3 resolves it against CloudFront.
     */
    public boolean holdsCloudFrontOriginAccessIdentity(String id) {
        return AccountAwareStorageBackend.entryInAnyAccount(oaiStore, accountId, id, identity -> true).isPresent();
    }

    public synchronized CloudFrontOriginAccessIdentity updateCloudFrontOriginAccessIdentity(
            String id, String ifMatch, CloudFrontOriginAccessIdentity updated) {
        CloudFrontOriginAccessIdentity existing = getCloudFrontOriginAccessIdentity(id);
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
        updated.setId(id);
        updated.setS3CanonicalUserId(existing.getS3CanonicalUserId());
        updated.setEtag(UUID.randomUUID().toString());
        oaiStore.put(id, updated);
        return updated;
    }

    public synchronized void deleteCloudFrontOriginAccessIdentity(String id, String ifMatch) {
        CloudFrontOriginAccessIdentity existing = getCloudFrontOriginAccessIdentity(id);
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
        if (originAccessIdentityInUse(id)) {
            throw CloudFrontErrors.cloudFrontOriginAccessIdentityInUse();
        }
        oaiStore.delete(id);
    }

    public List<CloudFrontOriginAccessIdentity> listCloudFrontOriginAccessIdentities(
            String marker, int maxItems) {
        List<CloudFrontOriginAccessIdentity> all = new ArrayList<>(oaiStore.scan(k -> true));
        return paginate(all, marker, maxItems, CloudFrontOriginAccessIdentity::getId);
    }

    private static void validateOriginAccessControl(OriginAccessControl oac) {
        if (oac == null) {
            throw new AwsException("InvalidArgument",
                    "The origin access control configuration is required.", 400);
        }
        List<String> violations = new ArrayList<>();
        addEnumViolation(violations, "originAccessControlOriginType", oac.getOriginAccessControlOriginType(),
                OAC_ORIGIN_TYPES);
        addEnumViolation(violations, "signingProtocol", oac.getSigningProtocol(), OAC_SIGNING_PROTOCOLS);
        addEnumViolation(violations, "signingBehavior", oac.getSigningBehavior(), OAC_SIGNING_BEHAVIORS);
        if (oac.getName() == null) {
            violations.add(nullViolation("name"));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.exception("MalformedXML", violations);
        }
        if (oac.getName().isEmpty()) {
            throw new AwsException("InvalidArgument", "The parameter Name is too small or empty.", 400);
        }
        if (oac.getName().length() > 64) {
            throw new AwsException("InvalidArgument", "The parameter Name is too big.", 400);
        }
        String originType = oac.getOriginAccessControlOriginType();
        if ("always-amz-auth".equals(oac.getSigningBehavior()) && !"lambda".equals(originType)) {
            throw new AwsException("InvalidArgument",
                    "The parameter SigningBehavior always-amz-auth is only supported with lambda origin type.", 400);
        }
        if ("sigv4a".equals(oac.getSigningProtocol()) && !"s3".equals(originType) && !"lambda".equals(originType)) {
            throw new AwsException("InvalidArgument",
                    "The parameter OriginType sigv4a is only supported with s3 or lambda origin types.", 400);
        }
        if ("execute-api".equals(originType)) {
            // AWS lists this origin type but refuses it.
            throw new AwsException("AccessDenied", "Access Denied.", 403);
        }
    }

    /** What an origin access control may not change while an origin uses it. */
    private static boolean changesHowItSigns(OriginAccessControl existing, OriginAccessControl updated) {
        return !Objects.equals(existing.getOriginAccessControlOriginType(), updated.getOriginAccessControlOriginType())
                || !Objects.equals(existing.getSigningProtocol(), updated.getSigningProtocol())
                || "always-amz-auth".equals(existing.getSigningBehavior())
                        != "always-amz-auth".equals(updated.getSigningBehavior());
    }

    private static void addEnumViolation(List<String> violations, String member, String value, List<String> values) {
        if (value == null) {
            violations.add(nullViolation(member));
        } else if (!values.contains(value)) {
            violations.add("Value '" + value + "' at 'originAccessControlConfig." + member
                    + "' failed to satisfy constraint: Member must satisfy enum value set: ["
                    + String.join(", ", values) + "]");
        }
    }

    private static String nullViolation(String member) {
        return SmithyValidationErrors.notNull("originAccessControlConfig." + member);
    }

    /** The kinds of Lambda origin CloudFront tells apart. */
    private enum LambdaOrigin { NONE, FUNCTION_URL, WEB_FUNCTION, GLOBAL_WEB_FUNCTION }

    /**
     * CloudFront knows a Lambda origin by its hostname alone, case sensitively. The endpoints of this
     * Floci end in its own host instead of {@code on.aws}.
     */
    private static Pattern lambdaOriginHost(EmulatorConfig config) {
        String authority = URI.create(config.effectiveBaseUrl()).getAuthority();
        String flociHost = Pattern.quote(RequestHost.withoutPort(authority)) + "(?::\\d+)?";
        return Pattern.compile(".+\\.(lambda-web|lambda-url)\\.(global|[a-z]{2,4}-[a-z-]+-\\d+)\\.(?:on\\.aws|"
                + flociHost + ")");
    }

    private LambdaOrigin lambdaOrigin(String domainName) {
        Matcher matcher = lambdaOriginHost.matcher(domainName == null ? "" : domainName);
        if (!matcher.matches()) {
            return LambdaOrigin.NONE;
        }
        boolean global = "global".equals(matcher.group(2));
        if ("lambda-url".equals(matcher.group(1))) {
            return global ? LambdaOrigin.NONE : LambdaOrigin.FUNCTION_URL;
        }
        return global ? LambdaOrigin.GLOBAL_WEB_FUNCTION : LambdaOrigin.WEB_FUNCTION;
    }

    /**
     * The origin access control an origin names has to exist, and suit a Lambda origin by the rules
     * CloudFront checks in this order. Then come the Lambda@Edge origin triggers it refuses in front
     * of the origins those controls sign.
     */
    private void validateOriginAccessControls(DistributionConfig config) {
        if (config == null || config.getOrigins() == null) {
            return;
        }
        Set<String> amzAuthOrigins = new HashSet<>();
        for (Origin origin : config.getOrigins()) {
            String oacId = origin == null ? null : origin.getOriginAccessControlId();
            if (oacId == null || oacId.isBlank()) {
                continue;
            }
            Optional<OriginAccessControl> oac = oacStore.get(oacId);
            if (oac.isEmpty()) {
                throw new AwsException("InvalidOriginAccessControl",
                        "The specified origin access control does not exist or is not valid.", 400);
            }
            validateOriginAccessControlFor(lambdaOrigin(origin.getDomainName()), oac.get());
            if ("always-amz-auth".equals(oac.get().getSigningBehavior())
                    || "sigv4a".equals(oac.get().getSigningProtocol())) {
                amzAuthOrigins.add(origin.getId());
            }
        }
        if (config.getDefaultCacheBehavior() != null) {
            rejectOriginTriggers(amzAuthOrigins, config.getDefaultCacheBehavior().getTargetOriginId(),
                    config.getDefaultCacheBehavior().getLambdaFunctionAssociations());
        }
        if (config.getCacheBehaviors() != null) {
            for (CacheBehavior behavior : config.getCacheBehaviors()) {
                rejectOriginTriggers(amzAuthOrigins, behavior.getTargetOriginId(),
                        behavior.getLambdaFunctionAssociations());
            }
        }
    }

    private static void validateOriginAccessControlFor(LambdaOrigin origin, OriginAccessControl oac) {
        boolean lambda = "lambda".equals(oac.getOriginAccessControlOriginType());
        boolean webFunction = origin == LambdaOrigin.WEB_FUNCTION || origin == LambdaOrigin.GLOBAL_WEB_FUNCTION;
        if (webFunction ? !lambda : (lambda && origin == LambdaOrigin.NONE)) {
            throw illegalOriginAccessConfiguration("The origin type and OAC origin type differ");
        }
        if (!lambda) {
            return;
        }
        boolean sigv4a = "sigv4a".equals(oac.getSigningProtocol());
        if (origin == LambdaOrigin.GLOBAL_WEB_FUNCTION && !sigv4a) {
            throw illegalOriginAccessConfiguration("This origin domain requires SigV4a signing protocol.");
        }
        if (origin != LambdaOrigin.GLOBAL_WEB_FUNCTION && sigv4a) {
            throw illegalOriginAccessConfiguration("SigV4a signing protocol is not compatible with this origin domain.");
        }
        boolean amzAuth = "always-amz-auth".equals(oac.getSigningBehavior());
        if (webFunction && !amzAuth) {
            throw illegalOriginAccessConfiguration("Lambda-Web origins require always-amz-auth signing behavior.");
        }
        if (!webFunction && amzAuth) {
            throw illegalOriginAccessConfiguration("always-amz-auth signing behavior requires a Lambda-Web origin.");
        }
    }

    private static AwsException illegalOriginAccessConfiguration(String reason) {
        return new AwsException("IllegalOriginAccessConfiguration", "Illegal configuration: " + reason, 400);
    }

    private static void rejectOriginTriggers(Set<String> amzAuthOrigins, String targetOriginId,
                                             List<Map<String, Object>> associations) {
        if (!amzAuthOrigins.contains(targetOriginId) || associations == null) {
            return;
        }
        for (Map<String, Object> association : associations) {
            Object eventType = association.get("EventType");
            if ("origin-request".equals(eventType) || "origin-response".equals(eventType)) {
                throw new AwsException("InvalidLambdaFunctionAssociation",
                        "Lambda@Edge origin triggers are incompatible with SigV4a and always-amz-auth origins."
                                + " Use a different origin or disassociate the function.", 400);
            }
        }
    }

    private boolean originAccessControlInUse(String id) {
        for (Distribution distribution : distStore.scan(k -> true)) {
            DistributionConfig config = distribution.getConfig();
            if (config == null || config.getOrigins() == null) {
                continue;
            }
            for (Origin origin : config.getOrigins()) {
                if (origin != null && id.equals(origin.getOriginAccessControlId())) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean originAccessIdentityInUse(String id) {
        for (Distribution distribution : distStore.scan(k -> true)) {
            DistributionConfig config = distribution.getConfig();
            if (config == null || config.getOrigins() == null) {
                continue;
            }
            for (Origin origin : config.getOrigins()) {
                if (origin != null && originAccessIdentityMatches(
                        origin.getS3OriginConfig() != null
                                ? origin.getS3OriginConfig().get("OriginAccessIdentity")
                                : null,
                        id)) {
                    return true;
                }
            }
        }
        for (StreamingDistribution distribution : streamingDistStore.scan(k -> true)) {
            if (originAccessIdentityMatches(distribution.getS3OriginAccessIdentity(), id)) {
                return true;
            }
        }
        return false;
    }

    private static boolean originAccessIdentityMatches(String reference, String id) {
        if (reference == null || reference.isBlank()) {
            return false;
        }
        String normalized = reference.startsWith("/") ? reference.substring(1) : reference;
        return normalized.equals("origin-access-identity/cloudfront/" + id);
    }

    // ── CloudFront Functions ──────────────────────────────────────────────────

    public CloudFrontFunction createFunction(CloudFrontFunction fn) {
        return createFunction(fn, Map.of());
    }

    public synchronized CloudFrontFunction createFunction(CloudFrontFunction fn, Map<String, String> tags) {
        validateFunctionRuntime(fn.getRuntime());
        validateKeyValueStoreAssociations(fn);
        // The bare name holds the DEVELOPMENT stage, and the LIVE stage of releases before
        // stage-aware keys.
        if (functionStore.get(fn.getName()).isPresent()
                || functionStore.get(functionKey(fn.getName(), "LIVE")).isPresent()) {
            throw CloudFrontErrors.functionAlreadyExists();
        }
        fn.setStage("DEVELOPMENT");
        fn.setStatus("UNPUBLISHED");
        fn.setEtag(UUID.randomUUID().toString());
        fn.setCreatedTime(Instant.now());
        fn.setLastModifiedTime(Instant.now());
        // A function's ARN is its name: only the new request's tags survive recreation.
        tagStore.delete(functionArn(fn.getName()));
        if (!tags.isEmpty()) {
            tagStore.put(functionArn(fn.getName()), new LinkedHashMap<>(tags));
        }
        functionStore.put(fn.getName(), fn);
        return fn;
    }

    /** The ARN of the function {@code name}, which is the one its tags are kept under. */
    public String functionArn(String name) {
        return arn("function/" + name);
    }

    public CloudFrontFunction describeFunction(String name, String stage) {
        String effectiveStage = normalizeFunctionStage(stage);
        Optional<CloudFrontFunction> function = functionStore.get(functionKey(name, effectiveStage));
        if (function.isEmpty() && "LIVE".equals(effectiveStage)) {
            // Releases before stage-aware keys stored a published LIVE function under
            // the bare name. Keep that state readable without exposing it as DEVELOPMENT.
            function = functionStore.get(name).filter(fn -> "LIVE".equals(fn.getStage()));
        }
        return function.filter(fn -> effectiveStage.equals(fn.getStage())).orElseThrow(() ->
                new AwsException("NoSuchFunctionExists",
                        "The specified function does not exist.", 404));
    }

    public synchronized CloudFrontFunction updateFunction(String name, String ifMatch,
                                                          CloudFrontFunction updated) {
        validateFunctionRuntime(updated.getRuntime());
        updated.setName(name);
        validateKeyValueStoreAssociations(updated);
        CloudFrontFunction existing = describeFunction(name, null);
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
        updated.setName(name);
        updated.setStage(existing.getStage());
        updated.setStatus(existing.getStatus());
        updated.setEtag(UUID.randomUUID().toString());
        updated.setCreatedTime(existing.getCreatedTime());
        updated.setLastModifiedTime(Instant.now());
        functionStore.put(name, updated);
        return updated;
    }

    public synchronized CloudFrontFunction publishFunction(String name, String ifMatch) {
        CloudFrontFunction development = describeFunction(name, "DEVELOPMENT");
        if (!development.getEtag().equals(ifMatch)) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
        CloudFrontFunction live = copyFunction(development);
        live.setStage("LIVE");
        live.setStatus("DEPLOYED");
        live.setEtag(UUID.randomUUID().toString());
        live.setLastModifiedTime(Instant.now());
        functionStore.put(functionKey(name, "LIVE"), live);
        return live;
    }

    public synchronized void deleteFunction(String name, String ifMatch) {
        CloudFrontFunction existing = functionStore.get(name)
                .or(() -> functionStore.get(functionKey(name, "LIVE")))
                .orElseThrow(() -> new AwsException("NoSuchFunctionExists",
                        "The specified function does not exist.", 404));
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
        if (functionInUse(functionArn(name))) {
            throw new AwsException("FunctionInUse",
                    "Cannot delete the function because it's attached to one or more cache behaviors.", 409);
        }
        functionStore.delete(name);
        functionStore.delete(functionKey(name, "LIVE"));
        tagStore.delete(functionArn(name));
    }

    private boolean functionInUse(String functionArn) {
        return distStore.scan(k -> true).stream()
                .map(Distribution::getConfig)
                .filter(Objects::nonNull)
                .anyMatch(config -> (config.getDefaultCacheBehavior() != null
                        && runsFunction(config.getDefaultCacheBehavior().getFunctionAssociations(), functionArn))
                        || (config.getCacheBehaviors() != null && config.getCacheBehaviors().stream()
                        .anyMatch(behavior -> runsFunction(behavior.getFunctionAssociations(), functionArn))));
    }

    private static boolean runsFunction(List<Map<String, String>> associations, String functionArn) {
        return associations != null && associations.stream()
                .anyMatch(association -> functionArn.equals(association.get("FunctionARN")));
    }

    public List<CloudFrontFunction> listFunctions(String stage, String marker, int maxItems) {
        List<CloudFrontFunction> all = new ArrayList<>(functionStore.scan(k -> true));
        if (stage != null && !stage.isEmpty()) {
            String effectiveStage = normalizeFunctionStage(stage);
            all = new ArrayList<>(all.stream()
                    .filter(f -> effectiveStage.equals(f.getStage()))
                    .toList());
        }
        all.sort(Comparator.comparing(CloudFrontFunction::getName)
                .thenComparing(CloudFrontFunction::getStage));
        return paginate(all, marker, maxItems, CloudFrontFunction::getName);
    }

    private static String functionKey(String name, String stage) {
        return switch (stage) {
            case "DEVELOPMENT" -> name;
            case "LIVE" -> name + "::LIVE";
            default -> throw invalidFunctionStage(stage);
        };
    }

    private static String normalizeFunctionStage(String stage) {
        String effectiveStage = stage == null || stage.isEmpty() ? "DEVELOPMENT" : stage;
        if (!"DEVELOPMENT".equals(effectiveStage) && !"LIVE".equals(effectiveStage)) {
            throw invalidFunctionStage(effectiveStage);
        }
        return effectiveStage;
    }

    private static void validateFunctionRuntime(String runtime) {
        if (runtime != null && !FUNCTION_RUNTIMES.contains(runtime)) {
            throw new AwsException("InvalidArgument",
                    "The parameter Runtime must be cloudfront-js-1.0 or cloudfront-js-2.0.", 400);
        }
    }

    private void validateKeyValueStoreAssociations(CloudFrontFunction fn) {
        List<String> arns = fn.getKeyValueStoreArns();
        if (arns == null || arns.isEmpty()) {
            return;
        }
        if (arns.size() > 1) {
            throw new AwsException("InvalidArgument",
                    "A function can be associated with at most one key value store.", 400);
        }
        if ("cloudfront-js-1.0".equals(fn.getRuntime())) {
            throw new AwsException("InvalidArgument",
                    "A key value store can only be associated with a cloudfront-js-2.0 function.", 400);
        }
        for (String arn : arns) {
            if (keyValueStores.findByArn(arn).isEmpty()) {
                throw new AwsException("EntityNotFound", "The specified KeyValueStore does not exist.", 404);
            }
            long otherFunctions = functionStore.scan(key -> true).stream()
                    .filter(other -> !other.getName().equals(fn.getName())
                            && other.getKeyValueStoreArns() != null
                            && other.getKeyValueStoreArns().contains(arn))
                    .map(CloudFrontFunction::getName)
                    .distinct()
                    .count();
            if (otherFunctions >= MAX_FUNCTIONS_PER_KEY_VALUE_STORE) {
                throw new AwsException("TooManyFunctionsAssociatedToKeyValueStore",
                        "A key value store can be associated with at most " + MAX_FUNCTIONS_PER_KEY_VALUE_STORE
                                + " functions.", 400);
            }
        }
    }

    // ── Key value stores ──────────────────────────────────────────────────────

    public KeyValueStore createKeyValueStore(String name, String comment, boolean hasImportSource) {
        if (hasImportSource) {
            throw new AwsException("InvalidArgument", "ImportSource is not supported.", 400);
        }
        return keyValueStores.create(name, comment);
    }

    public KeyValueStore describeKeyValueStore(String name) {
        return keyValueStores.describe(name);
    }

    public List<KeyValueStore> listKeyValueStores(String marker, int maxItems, String status) {
        return keyValueStores.list(marker, maxItems, status);
    }

    public KeyValueStore updateKeyValueStore(String name, String ifMatch, String comment) {
        return keyValueStores.update(name, ifMatch, comment);
    }

    public synchronized void deleteKeyValueStore(String name, String ifMatch) {
        KeyValueStore existing = keyValueStores.describe(name);
        boolean inUse = functionStore.scan(key -> true).stream()
                .anyMatch(fn -> fn.getKeyValueStoreArns() != null
                        && fn.getKeyValueStoreArns().contains(existing.getArn()));
        if (inUse) {
            throw new AwsException("CannotDeleteEntityWhileInUse",
                    "Cannot delete KeyValueStore " + name + " because it is associated with a function", 409);
        }
        keyValueStores.delete(name, ifMatch);
        tagStore.delete(existing.getArn());
    }

    private static AwsException invalidFunctionStage(String stage) {
        return new AwsException("InvalidArgument",
                "The parameter Stage must be DEVELOPMENT or LIVE: " + stage, 400);
    }

    private static CloudFrontFunction copyFunction(CloudFrontFunction source) {
        CloudFrontFunction copy = new CloudFrontFunction();
        copy.setName(source.getName());
        copy.setStage(source.getStage());
        copy.setStatus(source.getStatus());
        copy.setFunctionCode(source.getFunctionCode());
        copy.setRuntime(source.getRuntime());
        copy.setComment(source.getComment());
        copy.setKeyValueStoreArns(source.getKeyValueStoreArns() == null
                ? new ArrayList<>() : new ArrayList<>(source.getKeyValueStoreArns()));
        copy.setEtag(source.getEtag());
        copy.setCreatedTime(source.getCreatedTime());
        copy.setLastModifiedTime(source.getLastModifiedTime());
        return copy;
    }

    // ── Tags ──────────────────────────────────────────────────────────────────

    public Map<String, String> listTagsForResource(String arn) {
        return tagStore.get(arn).orElse(new LinkedHashMap<>());
    }

    public synchronized void tagResource(String arn, Map<String, String> tags) {
        Map<String, String> existing = new LinkedHashMap<>(tagStore.get(arn).orElse(new LinkedHashMap<>()));
        existing.putAll(tags);
        tagStore.put(arn, existing);
    }

    public synchronized void untagResource(String arn, List<String> tagKeys) {
        Map<String, String> existing = new LinkedHashMap<>(tagStore.get(arn).orElse(new LinkedHashMap<>()));
        tagKeys.forEach(existing::remove);
        tagStore.put(arn, existing);
    }

    // ── Continuous Deployment Policies ───────────────────────────────────────

    public synchronized ContinuousDeploymentPolicy createContinuousDeploymentPolicy(
            ContinuousDeploymentPolicy policy) {
        policy.setId(UUID.randomUUID().toString());
        policy.setLastModifiedTime(Instant.now());
        policy.setEtag(UUID.randomUUID().toString());
        cdpStore.put(policy.getId(), policy);
        return policy;
    }

    public ContinuousDeploymentPolicy getContinuousDeploymentPolicy(String id) {
        return cdpStore.get(id).orElseThrow(() ->
                new AwsException("NoSuchContinuousDeploymentPolicy",
                        "The specified continuous deployment policy does not exist.", 404));
    }

    public synchronized ContinuousDeploymentPolicy updateContinuousDeploymentPolicy(
            String id, String ifMatch, ContinuousDeploymentPolicy updated) {
        ContinuousDeploymentPolicy existing = getContinuousDeploymentPolicy(id);
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
        updated.setId(id);
        updated.setLastModifiedTime(Instant.now());
        updated.setEtag(UUID.randomUUID().toString());
        cdpStore.put(id, updated);
        return updated;
    }

    public synchronized void deleteContinuousDeploymentPolicy(String id, String ifMatch) {
        ContinuousDeploymentPolicy existing = getContinuousDeploymentPolicy(id);
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
        cdpStore.delete(id);
    }

    public List<ContinuousDeploymentPolicy> listContinuousDeploymentPolicies(String marker, int maxItems) {
        List<ContinuousDeploymentPolicy> all = new ArrayList<>(cdpStore.scan(k -> true));
        all.sort((a, b) -> a.getId().compareTo(b.getId()));
        return paginate(all, marker, maxItems, ContinuousDeploymentPolicy::getId);
    }

    // ── CopyDistribution ──────────────────────────────────────────────────────

    public synchronized Distribution copyDistribution(String primaryDistributionId, String callerReference,
                                                       Map<String, String> tags) {
        Distribution primary = getDistribution(primaryDistributionId);
        Distribution copy = new Distribution();
        copy.setConfig(primary.getConfig());
        if (copy.getConfig() != null) {
            copy.getConfig().setCallerReference(callerReference);
            copy.getConfig().setStaging(true);
        }
        return createDistribution(copy, tags);
    }

    // ── Public Keys ───────────────────────────────────────────────────────────

    public synchronized PublicKey createPublicKey(PublicKey key) {
        validatePublicKey(key);
        boolean duplicateCallerReference =
                publicKeyStore.scan(existing -> true).stream()
                        .anyMatch(existing -> Objects.equals(
                                existing.getCallerReference(),
                                key.getCallerReference()));
        if (duplicateCallerReference) {
            throw CloudFrontErrors.publicKeyAlreadyExists();
        }
        key.setId(generatePublicKeyId());
        key.setCreatedTime(Instant.now());
        key.setEtag(UUID.randomUUID().toString());
        publicKeyStore.put(key.getId(), key);
        return key;
    }

    public PublicKey getPublicKey(String id) {
        return publicKeyStore.get(id).orElseThrow(CloudFrontErrors::noSuchPublicKey);
    }

    public synchronized PublicKey updatePublicKey(String id, String ifMatch, PublicKey updated) {
        PublicKey existing = getPublicKey(id);
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException(
                    "PreconditionFailed",
                    "The precondition in one or more request-header fields evaluated to false.",
                    412);
        }
        validatePublicKey(updated);
        if (!Objects.equals(
                    existing.getCallerReference(),
                    updated.getCallerReference())
                || !Objects.equals(existing.getName(), updated.getName())
                || !Objects.equals(
                    existing.getEncodedKey(), updated.getEncodedKey())) {
            throw CloudFrontErrors.cannotChangeImmutablePublicKeyFields();
        }
        updated.setId(id);
        updated.setCreatedTime(existing.getCreatedTime());
        updated.setEtag(UUID.randomUUID().toString());
        publicKeyStore.put(id, updated);
        return updated;
    }

    public synchronized void deletePublicKey(String id, String ifMatch) {
        PublicKey existing = getPublicKey(id);
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException(
                    "PreconditionFailed",
                    "The precondition in one or more request-header fields evaluated to false.",
                    412);
        }
        if (publicKeyInUse(id)) {
            throw CloudFrontErrors.publicKeyInUse();
        }
        publicKeyStore.delete(id);
    }

    public List<PublicKey> listPublicKeys(String marker, int maxItems) {
        List<PublicKey> all = new ArrayList<>(publicKeyStore.scan(k -> true));
        all.sort((a, b) -> a.getId().compareTo(b.getId()));
        return paginate(all, marker, maxItems, PublicKey::getId);
    }

    /**
     * Resolves the PEM public key for a {@code Key-Pair-Id} used to sign a request, but only when that
     * public key is a member of one of the supplied key groups. Returns {@code null} when the key is
     * unknown or is not a member of any of those groups — i.e. it is not a trusted signer.
     */
    public String trustedPublicKeyPem(String keyPairId, List<String> keyGroupIds) {
        if (keyPairId == null || keyGroupIds == null || keyGroupIds.isEmpty()) {
            return null;
        }
        boolean trusted = false;
        for (String keyGroupId : keyGroupIds) {
            KeyGroup group = keyGroupStore.get(keyGroupId).orElse(null);
            if (group != null && group.getItems() != null && group.getItems().contains(keyPairId)) {
                trusted = true;
                break;
            }
        }
        if (!trusted) {
            return null;
        }
        return publicKeyStore.get(keyPairId).map(PublicKey::getEncodedKey).orElse(null);
    }

    public List<KeyGroup> activeTrustedKeyGroups(DistributionConfig config) {
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        if (config != null) {
            DefaultCacheBehavior defaultBehavior = config.getDefaultCacheBehavior();
            if (defaultBehavior != null
                    && defaultBehavior.isTrustedKeyGroupsEnabled()
                    && defaultBehavior.getTrustedKeyGroups() != null) {
                ids.addAll(defaultBehavior.getTrustedKeyGroups());
            }
            if (config.getCacheBehaviors() != null) {
                for (CacheBehavior behavior : config.getCacheBehaviors()) {
                    if (behavior != null
                            && behavior.isTrustedKeyGroupsEnabled()
                            && behavior.getTrustedKeyGroups() != null) {
                        ids.addAll(behavior.getTrustedKeyGroups());
                    }
                }
            }
        }
        return ids.stream().map(this::getKeyGroup).toList();
    }

    // ── Key Groups ────────────────────────────────────────────────────────────

    public synchronized KeyGroup createKeyGroup(KeyGroup group) {
        validateKeyGroup(group);
        validateUniqueKeyGroupName(group.getName(), null);
        group.setId(UUID.randomUUID().toString());
        group.setLastModifiedTime(Instant.now());
        group.setEtag(UUID.randomUUID().toString());
        keyGroupStore.put(group.getId(), group);
        return group;
    }

    public KeyGroup getKeyGroup(String id) {
        return keyGroupStore.get(id).orElseThrow(CloudFrontErrors::noSuchKeyGroup);
    }

    /** GetKeyGroup: an id outside the UUID shape is reported as unreadable. */
    public KeyGroup describeKeyGroup(String id) {
        return keyGroupStore.get(id).orElseThrow(() -> CloudFrontErrors.noSuchKeyGroup(id));
    }

    public synchronized KeyGroup updateKeyGroup(String id, String ifMatch, KeyGroup updated) {
        KeyGroup existing = getKeyGroup(id);
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException(
                    "PreconditionFailed",
                    "The precondition in one or more request-header fields evaluated to false.",
                    412);
        }
        validateKeyGroup(updated);
        validateUniqueKeyGroupName(updated.getName(), id);
        updated.setId(id);
        updated.setLastModifiedTime(Instant.now());
        updated.setEtag(UUID.randomUUID().toString());
        keyGroupStore.put(id, updated);
        return updated;
    }

    public synchronized void deleteKeyGroup(String id, String ifMatch) {
        KeyGroup existing = getKeyGroup(id);
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException(
                    "PreconditionFailed",
                    "The precondition in one or more request-header fields evaluated to false.",
                    412);
        }
        if (keyGroupInUse(id)) {
            throw new AwsException(
                    "ResourceInUse",
                    "Cannot delete this resource because it is in use.",
                    409);
        }
        keyGroupStore.delete(id);
    }

    private void validateUniqueKeyGroupName(String name, String excludedId) {
        boolean duplicate = keyGroupStore.scan(group -> true).stream()
                .anyMatch(group -> !Objects.equals(excludedId, group.getId())
                        && Objects.equals(name, group.getName()));
        if (duplicate) {
            throw CloudFrontErrors.keyGroupAlreadyExists();
        }
    }

    public List<KeyGroup> listKeyGroups(String marker, int maxItems) {
        List<KeyGroup> all = new ArrayList<>(keyGroupStore.scan(k -> true));
        all.sort((a, b) -> a.getId().compareTo(b.getId()));
        return paginate(all, marker, maxItems, KeyGroup::getId);
    }

    private static void validatePublicKey(PublicKey key) {
        if (key == null
                || key.getCallerReference() == null
                || key.getCallerReference().isBlank()
                || key.getName() == null
                || key.getName().isBlank()
                || key.getEncodedKey() == null
                || key.getEncodedKey().isBlank()) {
            throw new AwsException(
                    "InvalidArgument",
                    "CallerReference, Name, and EncodedKey are required.",
                    400);
        }
        if (key.getComment() != null && key.getComment().length() > 128) {
            throw new AwsException(
                    "InvalidArgument", "The comment must be 128 characters or fewer.", 400);
        }
        try {
            CloudFrontSignatureVerifier.parseSupportedPublicKey(
                    key.getEncodedKey());
        } catch (Exception e) {
            throw new AwsException(
                    "InvalidArgument",
                    "The encoded public key must be RSA-2048 or ECDSA P-256 in X.509 PEM format.",
                    400);
        }
    }

    private void validateKeyGroup(KeyGroup group) {
        if (group == null || group.getName() == null || group.getName().isBlank()) {
            throw new AwsException(
                    "InvalidArgument", "The parameter Name is required.", 400);
        }
        if (group.getComment() != null && group.getComment().length() > 128) {
            throw new AwsException(
                    "InvalidArgument", "The comment must be 128 characters or fewer.", 400);
        }
        List<String> items = group.getItems();
        if (items == null || items.isEmpty()) {
            throw new AwsException(
                    "InvalidArgument",
                    "A key group must contain at least one public key.",
                    400);
        }
        if (items.size() > 5) {
            throw new AwsException(
                    "TooManyPublicKeysInKeyGroup",
                    "A key group can contain at most five public keys.",
                    400);
        }
        if (new LinkedHashSet<>(items).size() != items.size()) {
            throw new AwsException(
                    "InvalidArgument",
                    "A public key cannot appear more than once in a key group.",
                    400);
        }
        for (String publicKeyId : items) {
            if (publicKeyId == null
                    || publicKeyId.isBlank()
                    || publicKeyStore.get(publicKeyId).isEmpty()) {
                throw CloudFrontErrors.publicKeyMissingFromKeyGroup();
            }
        }
    }

    private void validateTrustedKeyGroups(DistributionConfig config) {
        if (config == null) {
            return;
        }
        DefaultCacheBehavior defaultBehavior = config.getDefaultCacheBehavior();
        if (defaultBehavior != null) {
            validateTrustedKeyGroups(
                    defaultBehavior.isTrustedKeyGroupsEnabled(),
                    defaultBehavior.getTrustedKeyGroups());
        }
        if (config.getCacheBehaviors() != null) {
            for (CacheBehavior behavior : config.getCacheBehaviors()) {
                if (behavior != null) {
                    validateTrustedKeyGroups(
                            behavior.isTrustedKeyGroupsEnabled(),
                            behavior.getTrustedKeyGroups());
                }
            }
        }
    }

    private void validateTrustedKeyGroups(
            boolean enabled, List<String> keyGroupIds) {
        List<String> ids = keyGroupIds != null ? keyGroupIds : List.of();
        if (enabled && ids.isEmpty()) {
            throw CloudFrontErrors.trustedKeyGroupsEnabledWithoutItems();
        }
        for (String keyGroupId : ids) {
            if (keyGroupId == null
                    || keyGroupId.isBlank()
                    || keyGroupStore.get(keyGroupId).isEmpty()) {
                throw CloudFrontErrors.trustedKeyGroupDoesNotExist();
            }
        }
    }

    private boolean publicKeyInUse(String id) {
        for (KeyGroup group : keyGroupStore.scan(k -> true)) {
            if (group.getItems() != null && group.getItems().contains(id)) {
                return true;
            }
        }
        return false;
    }

    private boolean keyGroupInUse(String id) {
        for (Distribution distribution : distStore.scan(k -> true)) {
            DistributionConfig config = distribution.getConfig();
            if (config == null) {
                continue;
            }
            DefaultCacheBehavior defaultBehavior =
                    config.getDefaultCacheBehavior();
            if (defaultBehavior != null
                    && defaultBehavior.getTrustedKeyGroups() != null
                    && defaultBehavior.getTrustedKeyGroups().contains(id)) {
                return true;
            }
            if (config.getCacheBehaviors() != null) {
                for (CacheBehavior behavior : config.getCacheBehaviors()) {
                    if (behavior != null
                            && behavior.getTrustedKeyGroups() != null
                            && behavior.getTrustedKeyGroups().contains(id)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    // ── Realtime Log Configs ──────────────────────────────────────────────────

    public synchronized RealtimeLogConfig createRealtimeLogConfig(RealtimeLogConfig cfg) {
        if (realtimeLogConfigStore.get(cfg.getName()).isPresent()) {
            throw new AwsException("RealtimeLogConfigAlreadyExists",
                    "A real-time log configuration with this name already exists.", 409);
        }
        String arn = arn("realtime-log-config/" + cfg.getName());
        cfg.setArn(arn);
        realtimeLogConfigStore.put(cfg.getName(), cfg);
        return cfg;
    }

    public RealtimeLogConfig getRealtimeLogConfig(String nameOrArn) {
        if (nameOrArn == null) {
            throw new AwsException("InvalidArgument", "The parameter Name/ARN must be provided.", 400);
        }
        if (AwsArnUtils.looksLikeArn(nameOrArn)) {
            // The ARN must equal the stored one, so another account's ARN ending in the same name misses.
            String name = nameOrArn.substring(nameOrArn.lastIndexOf('/') + 1);
            return realtimeLogConfigStore.get(name).filter(c -> nameOrArn.equals(c.getArn())).orElseThrow(() ->
                    new AwsException("NoSuchRealtimeLogConfig",
                            "The specified real-time log configuration does not exist.", 404));
        }
        return realtimeLogConfigStore.get(nameOrArn).orElseThrow(() ->
                new AwsException("NoSuchRealtimeLogConfig",
                        "The specified real-time log configuration does not exist.", 404));
    }

    /**
     * Resolves the config an update or delete names. A pair naming different configs is refused with
     * {@code mismatchMessage} and changes nothing; Name and ARN naming the same config is accepted.
     */
    private RealtimeLogConfig resolveRealtimeLogConfig(String name, String arn, String missingMessage,
                                                       String mismatchMessage) {
        boolean hasName = name != null && !name.isEmpty();
        boolean hasArn = arn != null && !arn.isEmpty();
        if (!hasName && !hasArn) {
            throw new AwsException("InvalidArgument", missingMessage, 400);
        }
        RealtimeLogConfig existing = getRealtimeLogConfig(hasName ? name : arn);
        if (hasName && hasArn && !arn.equals(existing.getArn())) {
            throw new AwsException("InvalidArgument", mismatchMessage, 400);
        }
        return existing;
    }

    public synchronized RealtimeLogConfig updateRealtimeLogConfig(RealtimeLogConfig updated, String name, String arn,
                                                                  boolean keepSamplingRate) {
        String message = "Invalid parameter received. Name/ARN";
        RealtimeLogConfig existing = resolveRealtimeLogConfig(name, arn, message, message);
        updated.setName(existing.getName());
        if (keepSamplingRate) {
            updated.setSamplingRate(existing.getSamplingRate());
        }
        // EndPoints, Fields and SamplingRate are optional on update; an omitted list keeps the saved value.
        if (updated.getEndPoints() == null || updated.getEndPoints().isEmpty()) {
            updated.setEndPoints(existing.getEndPoints());
        }
        if (updated.getFields() == null || updated.getFields().isEmpty()) {
            updated.setFields(existing.getFields());
        }
        updated.setArn(arn("realtime-log-config/" + updated.getName()));
        realtimeLogConfigStore.put(updated.getName(), updated);
        return updated;
    }

    public synchronized void deleteRealtimeLogConfig(String name, String arn) {
        RealtimeLogConfig existing = resolveRealtimeLogConfig(name, arn,
                "The parameter Name/ARN must be provided.",
                "The parameter Name/ARN must refer to the same realtime log config.");
        realtimeLogConfigStore.delete(existing.getName());
    }

    public List<RealtimeLogConfig> listRealtimeLogConfigs(String marker, int maxItems) {
        List<RealtimeLogConfig> all = new ArrayList<>(realtimeLogConfigStore.scan(k -> true));
        all.sort((a, b) -> a.getName().compareTo(b.getName()));
        return paginate(all, marker, maxItems, RealtimeLogConfig::getName);
    }

    // ── Streaming Distributions ───────────────────────────────────────────────

    public StreamingDistribution createStreamingDistribution(StreamingDistribution sd) {
        return createStreamingDistribution(sd, Map.of());
    }

    public synchronized StreamingDistribution createStreamingDistribution(StreamingDistribution sd,
                                                                          Map<String, String> tags) {
        String id = generateDistributionId();
        sd.setId(id);
        sd.setArn(arn("streaming-distribution/" + id));
        sd.setDomainName(domainNameFor(id));
        sd.setStatus("Deployed");
        sd.setLastModifiedTime(Instant.now());
        sd.setEtag(UUID.randomUUID().toString());
        if (!tags.isEmpty()) {
            tagStore.put(sd.getArn(), new LinkedHashMap<>(tags));
        }
        streamingDistStore.put(id, sd);
        return sd;
    }

    public StreamingDistribution getStreamingDistribution(String id) {
        return streamingDistStore.get(id).orElseThrow(() ->
                new AwsException("NoSuchStreamingDistribution",
                        "The specified streaming distribution does not exist.", 404));
    }

    public synchronized StreamingDistribution updateStreamingDistribution(String id, String ifMatch,
                                                                           StreamingDistribution updated) {
        StreamingDistribution existing = getStreamingDistribution(id);
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
        updated.setId(id);
        updated.setArn(existing.getArn());
        updated.setDomainName(existing.getDomainName());
        updated.setStatus("Deployed");
        updated.setLastModifiedTime(Instant.now());
        updated.setEtag(UUID.randomUUID().toString());
        streamingDistStore.put(id, updated);
        return updated;
    }

    public synchronized void deleteStreamingDistribution(String id, String ifMatch) {
        StreamingDistribution existing = getStreamingDistribution(id);
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
        if (existing.isEnabled()) {
            throw new AwsException("StreamingDistributionNotDisabled",
                    "The streaming distribution you are trying to delete has not been disabled.", 409);
        }
        streamingDistStore.delete(id);
        tagStore.delete(existing.getArn());
    }

    // ── Field-Level Encryption Configs ────────────────────────────────────────

    public synchronized FieldLevelEncryptionConfig createFieldLevelEncryptionConfig(
            FieldLevelEncryptionConfig cfg) {
        cfg.setId(UUID.randomUUID().toString());
        cfg.setLastModifiedTime(Instant.now());
        cfg.setEtag(UUID.randomUUID().toString());
        fleConfigStore.put(cfg.getId(), cfg);
        return cfg;
    }

    public FieldLevelEncryptionConfig getFieldLevelEncryptionConfig(String id) {
        return fleConfigStore.get(id).orElseThrow(CloudFrontErrors::noSuchFieldLevelEncryptionConfig);
    }

    public synchronized FieldLevelEncryptionConfig updateFieldLevelEncryptionConfig(
            String id, String ifMatch, FieldLevelEncryptionConfig updated) {
        FieldLevelEncryptionConfig existing = getFieldLevelEncryptionConfig(id);
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
        updated.setId(id);
        updated.setLastModifiedTime(Instant.now());
        updated.setEtag(UUID.randomUUID().toString());
        fleConfigStore.put(id, updated);
        return updated;
    }

    public synchronized void deleteFieldLevelEncryptionConfig(String id, String ifMatch) {
        FieldLevelEncryptionConfig existing = getFieldLevelEncryptionConfig(id);
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
        fleConfigStore.delete(id);
    }

    public List<FieldLevelEncryptionConfig> listFieldLevelEncryptionConfigs(String marker, int maxItems) {
        List<FieldLevelEncryptionConfig> all = new ArrayList<>(fleConfigStore.scan(k -> true));
        all.sort((a, b) -> a.getId().compareTo(b.getId()));
        return paginate(all, marker, maxItems, FieldLevelEncryptionConfig::getId);
    }

    // ── Field-Level Encryption Profiles ──────────────────────────────────────

    public synchronized FieldLevelEncryptionProfile createFieldLevelEncryptionProfile(
            FieldLevelEncryptionProfile profile) {
        profile.setId(UUID.randomUUID().toString());
        profile.setLastModifiedTime(Instant.now());
        profile.setEtag(UUID.randomUUID().toString());
        fleProfileStore.put(profile.getId(), profile);
        return profile;
    }

    public FieldLevelEncryptionProfile getFieldLevelEncryptionProfile(String id) {
        return fleProfileStore.get(id).orElseThrow(CloudFrontErrors::noSuchFieldLevelEncryptionProfile);
    }

    /** GetFieldLevelEncryptionProfile: an id of another resource kind is reported as unreadable. */
    public FieldLevelEncryptionProfile describeFieldLevelEncryptionProfile(String id) {
        return fleProfileStore.get(id).orElseThrow(() -> CloudFrontErrors.noSuchFieldLevelEncryptionProfile(id));
    }

    public synchronized FieldLevelEncryptionProfile updateFieldLevelEncryptionProfile(
            String id, String ifMatch, FieldLevelEncryptionProfile updated) {
        FieldLevelEncryptionProfile existing = getFieldLevelEncryptionProfile(id);
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
        updated.setId(id);
        updated.setLastModifiedTime(Instant.now());
        updated.setEtag(UUID.randomUUID().toString());
        fleProfileStore.put(id, updated);
        return updated;
    }

    public synchronized void deleteFieldLevelEncryptionProfile(String id, String ifMatch) {
        FieldLevelEncryptionProfile existing = getFieldLevelEncryptionProfile(id);
        if (!existing.getEtag().equals(ifMatch)) {
            throw new AwsException("InvalidIfMatchVersion",
                    "The If-Match version is missing or not valid for the resource.", 400);
        }
        fleProfileStore.delete(id);
    }

    public List<FieldLevelEncryptionProfile> listFieldLevelEncryptionProfiles(String marker, int maxItems) {
        List<FieldLevelEncryptionProfile> all = new ArrayList<>(fleProfileStore.scan(k -> true));
        all.sort((a, b) -> a.getId().compareTo(b.getId()));
        return paginate(all, marker, maxItems, FieldLevelEncryptionProfile::getId);
    }

    // ── Monitoring Subscriptions ──────────────────────────────────────────────

    public synchronized MonitoringSubscription createMonitoringSubscription(
            String distributionId, MonitoringSubscription subscription) {
        getDistribution(distributionId);
        subscription.setDistributionId(distributionId);
        monitoringStore.put(distributionId, subscription);
        return subscription;
    }

    public MonitoringSubscription getMonitoringSubscription(String distributionId) {
        return monitoringStore.get(distributionId).orElseThrow(CloudFrontErrors::noSuchMonitoringSubscription);
    }

    public synchronized void deleteMonitoringSubscription(String distributionId) {
        getMonitoringSubscription(distributionId);
        monitoringStore.delete(distributionId);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /** A CloudFront ARN: global, so it carries no region and takes the request's partition. */
    public String arn(String resource) {
        return regionResolver.buildGlobalArn("cloudfront", accountId, resource);
    }

    private static String generateDistributionId() {
        return "E" + randomIdSuffix(13);
    }

    /** AWS issues public key ids as K + 13 characters; the value travels in Key-Pair-Id. */
    private static String generatePublicKeyId() {
        return "K" + randomIdSuffix(13);
    }

    private static String generateInvalidationId() {
        return "I" + randomIdSuffix(13);
    }

    private static <T> List<T> mergeCustomAndManaged(String type, String policyLabel,
                                                     Collection<T> custom, Collection<T> managed,
                                                     Function<T, String> nameFn,
                                                     Function<T, String> idFn) {
        if (type != null && !"custom".equals(type) && !"managed".equals(type)) {
            throw new AwsException("InvalidArgument",
                    policyLabel + " Type must be managed or custom.", 400);
        }
        List<T> all = new ArrayList<>();
        if (!"managed".equals(type)) {
            all.addAll(custom);
        }
        if (!"custom".equals(type)) {
            all.addAll(managed);
        }
        all.sort((a, b) -> nameFn.apply(a) != null && nameFn.apply(b) != null
                ? nameFn.apply(a).compareTo(nameFn.apply(b))
                : idFn.apply(a).compareTo(idFn.apply(b)));
        return all;
    }

    private <T> List<T> paginate(List<T> all, String marker, int maxItems,
                                  Function<T, String> keyFn) {
        if (marker != null && !marker.isEmpty()) {
            int idx = 0;
            for (int i = 0; i < all.size(); i++) {
                if (marker.equals(keyFn.apply(all.get(i)))) {
                    idx = i + 1;
                    break;
                }
            }
            all = all.subList(idx, all.size());
        }
        if (maxItems > 0 && all.size() > maxItems) {
            return all.subList(0, maxItems);
        }
        return all;
    }
}
