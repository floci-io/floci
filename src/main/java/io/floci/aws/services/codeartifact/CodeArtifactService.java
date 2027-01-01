package io.floci.aws.services.codeartifact;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.FileTrees;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.ParameterWindows;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.StreamingResponses;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.codeartifact.model.CodeArtifactDomain;
import io.floci.aws.services.codeartifact.model.CodeArtifactPackageVersion;
import io.floci.aws.services.codeartifact.model.CodeArtifactRepository;
import io.floci.aws.services.codeartifact.model.ExternalConnection;
import io.floci.aws.services.codeartifact.model.PackageAsset;
import io.floci.aws.services.codeartifact.model.PackageGroup;
import io.floci.aws.services.codeartifact.model.PackageGroupRestriction;
import io.floci.aws.services.codeartifact.model.PackageOriginConfig;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.TokenCreator;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@ApplicationScoped
public class CodeArtifactService implements Resettable {

    /** name -> packageFormat, the fixed real set of AWS-hosted public upstream connections. */
    private static final Map<String, String> EXTERNAL_CONNECTIONS = Map.ofEntries(
            Map.entry("public:maven-clojars", "maven"),
            Map.entry("public:maven-commonsware", "maven"),
            Map.entry("public:maven-googleandroid", "maven"),
            Map.entry("public:maven-gradleplugins", "maven"),
            Map.entry("public:maven-central", "maven"),
            Map.entry("public:npmjs", "npm"),
            Map.entry("public:nuget-org", "nuget"),
            Map.entry("public:pypi", "pypi"),
            Map.entry("public:ruby-gems-org", "ruby"),
            Map.entry("public:crates-io", "cargo"));

    private static final Set<String> PACKAGE_FORMATS =
            Set.of("npm", "pypi", "maven", "nuget", "generic", "ruby", "swift", "cargo");
    private static final Set<String> ENDPOINT_TYPES = Set.of("dualstack", "ipv4");
    /**
     * Formats served by a real package-manager-protocol proxy backed by a per-format sidecar, and
     * so need an {@link #ensureFormatContainerId} entry assigned at creation. Adding the next
     * format's proxy only needs a new entry here; {@link CodeArtifactRepository#getSidecarContainerIds()}
     * and the backfill in {@link #ensureFormatContainerId} already handle it, including for
     * repositories created before that format's proxy existed.
     */
    private static final List<String> CONTAINER_BACKED_FORMATS = List.of("maven", "npm", "pypi", "nuget", "cargo");
    private static final Set<String> ORIGIN_RESTRICTION_VALUES = Set.of("ALLOW", "BLOCK");
    /**
     * Formats AWS documents as valid for {@code GetPackageVersionReadme} specifically: the
     * action's own request parameter doc gives "Valid Values: npm | pypi | nuget", narrower than
     * the shared eight-value {@code PackageFormat} wire enum every other package-version action
     * here accepts. Maven, Swift, generic, Ruby, and Cargo package versions carry no readme at
     * all in real CodeArtifact, so a request for one of those formats is rejected outright rather
     * than silently 404ing the way an unimplemented capability elsewhere here might.
     */
    private static final Set<String> README_FORMATS = Set.of("npm", "pypi", "nuget");
    /**
     * Formats AWS documents as valid for {@code ListPackageVersionDependencies} specifically: the
     * action's own request parameter doc gives "Valid Values: npm | pypi | maven | nuget",
     * narrower than the shared eight-value {@code PackageFormat} wire enum every other
     * package-version action here accepts. Generic, Ruby, Swift, and (despite its sparse index
     * already carrying a real {@code deps} array) Cargo package versions are rejected outright for
     * this action rather than silently 404ing or extending AWS's own documented scope.
     */
    private static final Set<String> DEPENDENCY_FORMATS = Set.of("npm", "pypi", "maven", "nuget");
    /** The real {@code PackageVersionStatus} wire enum, confirmed against {@code service-2.json}. */
    private static final Set<String> PACKAGE_VERSION_STATUSES =
            Set.of("Published", "Unfinished", "Unlisted", "Archived", "Disposed", "Deleted");
    /** The real {@code PackageVersionOriginType} wire enum. Floci never ingests from an external
     * connection, so every version {@link #listPackageVersions} ever reports is {@code INTERNAL}. */
    private static final Set<String> ORIGIN_TYPES = Set.of("INTERNAL", "EXTERNAL", "UNKNOWN");
    /** {@code UpdatePackageVersionsStatusRequest.targetStatus}'s own documented valid values:
     * {@code Unfinished} is deliberately excluded (see {@link #updatePackageVersionsStatus}'s own
     * javadoc), and {@code Disposed}/{@code Deleted} each have their own separate action instead. */
    private static final Set<String> UPDATE_TARGET_STATUSES = Set.of("Published", "Unlisted", "Archived");
    /** {@code UpdatePackageVersionsStatusRequest.expectedStatus}'s own documented valid values. */
    private static final Set<String> UPDATE_EXPECTED_STATUSES =
            Set.of("Published", "Unlisted", "Archived", "Unfinished");
    /** {@code DisposePackageVersionsRequest.expectedStatus}'s own documented valid values: wider
     * than {@link #UPDATE_EXPECTED_STATUSES} by exactly {@code Disposed} itself. */
    private static final Set<String> DISPOSE_EXPECTED_STATUSES =
            Set.of("Published", "Unlisted", "Archived", "Unfinished", "Disposed");
    /** The statuses whose versions a package manager's own version list leaves out. The user guide's packages
     * overview says an {@code Unlisted} version "is not included in the list of versions returned to package
     * managers", an {@code Archived} one "will not be included in the list of versions returned to package
     * managers", and a {@code Disposed} one "doesn't appear in listings". */
    private static final Set<String> LEFT_OFF_PACKAGE_MANAGER_LISTS = Set.of("Unlisted", "Archived", "Disposed");

    /** The real {@code PackageGroupOriginRestrictionType} wire enum, in the order every
     * restrictions map this service returns iterates them. */
    private static final List<String> PACKAGE_GROUP_RESTRICTION_TYPES =
            List.of("PUBLISH", "EXTERNAL_UPSTREAM", "INTERNAL_UPSTREAM");
    /** The pattern of the root package group every domain holds from its creation, which matches every package. */
    static final String ROOT_PACKAGE_GROUP = "/*";
    /** The description CodeArtifact gives the root package group, the same in every domain. */
    private static final String ROOT_PACKAGE_GROUP_DESCRIPTION = "Default root package group";
    /** The real {@code PackageGroupOriginRestrictionMode} wire enum. */
    private static final Set<String> PACKAGE_GROUP_MODES =
            Set.of("ALLOW", "ALLOW_SPECIFIC_REPOSITORIES", "BLOCK", "INHERIT");
    /** {@code PackageGroupPattern}'s own wire pattern: any run of characters that are neither a
     * Unicode "Other" category codepoint nor whitespace, 2-520 characters long. Deliberately not
     * reused from {@link #PACKAGE_TOKEN}: that pattern forbids {@code #}/{@code /}/whitespace,
     * but a package group pattern's own {@code /}-separated shape and {@code $}/{@code ~}/{@code *}
     * terminators are exactly what {@link PackageGroupPatterns#parse} exists to interpret, so this
     * only rejects what AWS itself rejects at the wire level, leaving syntax validation to parse().
     */
    private static final Pattern PACKAGE_GROUP_PATTERN_TOKEN = Pattern.compile("[^\\p{C}\\p{IsWhitespace}]+");

    private static final Logger LOG = Logger.getLogger(CodeArtifactService.class);

    private static final Pattern DOMAIN_NAME = Pattern.compile("[a-z][a-z0-9\\-]{0,48}[a-z0-9]");
    private static final Pattern REPOSITORY_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._\\-]{1,99}");
    private static final Pattern ACCOUNT_ID = Pattern.compile("[0-9]{12}");
    private static final Pattern PACKAGE_TOKEN = Pattern.compile("[^#/\\s]+");
    // Matches the wire model's AssetName pattern exactly: any non-empty string with no
    // control/format/unassigned/surrogate/private-use characters. Without this, an asset name
    // containing '\r'/'\n' would be echoed back verbatim in the X-AssetName response header.
    private static final Pattern ASSET_NAME = Pattern.compile("\\P{C}+");
    // CopyPackageVersionsRequest.versionRevisions' map value pattern: "\S+", no whitespace
    // anywhere in the string (not merely non-blank; a value containing an interior space is
    // just as malformed as an all-whitespace one).
    private static final Pattern VERSION_REVISION_VALUE = Pattern.compile("\\S+");
    private static final List<String> ASSET_HASH_ALGORITHMS = List.of("MD5", "SHA-1", "SHA-256", "SHA-512");
    // Package-private: reused by CodeArtifactMavenController so the Maven proxy enforces the same
    // documented 5 GB AWS quota rather than duplicating the constant.
    static final long MAX_ASSET_FILE_SIZE_BYTES = 5L * 1024 * 1024 * 1024;
    // Package-private: the pypi/NuGet push controllers stage their whole raw multipart request
    // body to disk before they have parsed far enough to know the real asset's own size (the
    // envelope's boundaries, headers, and handful of small text fields have no size semantics of
    // their own against the 5 GB asset quota). Without a cap on that staging step itself, a
    // client could still force an arbitrarily large, wholly uncapped file onto disk before the
    // real per-asset quota check downstream ever gets a chance to run. 64 MiB of slack is many
    // times more than any real multipart envelope's own overhead ever needs.
    static final long MAX_MULTIPART_ENVELOPE_BYTES = MAX_ASSET_FILE_SIZE_BYTES + 64L * 1024 * 1024;
    private static final int MAX_ASSETS_PER_PACKAGE_VERSION = 350;
    // AWS's own wire model: every batch package-version action's own PackageVersionList shape
    // (CopyPackageVersionsRequest.versions, UpdatePackageVersionsStatusRequest.versions,
    // DisposePackageVersionsRequest.versions) has "Array Members: Maximum number of 100 items."
    // Applied the same way to versionRevisions, the alternate way of naming the same set of
    // versions.
    private static final int MAX_PACKAGE_VERSIONS_PER_BATCH_CALL = 100;
    // Each batch action's own versionRevisions map value: "Maximum length of 50."
    private static final int MAX_REVISION_LENGTH = 50;
    private static final int MAX_DOMAINS_PER_ACCOUNT = 10;
    private static final int MAX_REPOSITORIES_PER_DOMAIN = 1000;
    private static final String ASSET_STORAGE_DIR = "codeartifact-assets";
    private static final int TOKEN_RANDOM_BYTES = 32;

    public record DomainView(CodeArtifactDomain domain, int repositoryCount, long assetSizeBytes) {}
    public record ResourcePolicy(String resourceArn, String revision, String document) {}
    public record PublishPackageVersionResult(CodeArtifactPackageVersion packageVersion, PackageAsset asset) {}
    public record PackageVersionAssetResult(PackageAsset asset, String packageVersionRevision) {}
    /**
     * {@link PackageVersionAssetResult}'s streamed sibling, for {@code GetPackageVersionAsset}'s
     * real HTTP entry point: the caller owns closing {@code content}. {@code contentLength} is -1
     * when it could not be determined up front.
     */
    public record PackageVersionAssetStreamResult(InputStream content, long contentLength, String assetName,
            String packageVersionRevision) {}
    public record PackageVersionReadmeResult(String format, String namespace, String packageName, String version,
            String versionRevision, String readme) {}
    public record SuccessfulPackageVersionInfo(String revision, String status) {}
    public record PackageVersionError(String errorCode, String errorMessage) {}
    public record CopyPackageVersionsResult(Map<String, SuccessfulPackageVersionInfo> successfulVersions,
                                              Map<String, PackageVersionError> failedVersions) {}
    public record AssetSummary(String name, long size, Map<String, String> hashes) {}
    public record PackageVersionAssetsListResult(String format, String namespace, String packageName,
            String version, String versionRevision, List<AssetSummary> assets, String nextToken) {}
    public record PackageDependency(String namespace, String packageName, String dependencyType,
            String versionRequirement) {}
    public record PackageVersionDependenciesListResult(String format, String namespace, String packageName,
            String version, String versionRevision, List<PackageDependency> dependencies, String nextToken) {}
    public record PackageVersionSummary(String version, String revision, String status, String originType,
            String externalConnectionName, String upstreamRepositoryName) {}
    public record ListPackageVersionsResult(String format, String namespace, String packageName,
            String defaultDisplayVersion, List<PackageVersionSummary> versions, String nextToken) {}
    public record PackageSummaryEntry(String format, String namespace, String packageName,
            String publishRestriction, String upstreamRestriction) {}
    public record ListPackagesResult(List<PackageSummaryEntry> packages, String nextToken) {}
    /** Every package a repository holds, regardless of format, before origin-restriction filtering
     * and pagination are applied in {@link #listPackages}. */
    private record PackageCoordinate(String format, String namespace, String packageName) {}

    /**
     * {@link #allPackagesInRepository}'s own two outputs, kept together so {@link #listPackages}
     * never has to re-derive one from the other: {@code coordinates} is already deduplicated and
     * normalized, and {@code originConfigsByCoordinate} is keyed by that exact same normalized
     * coordinate, resolved from the one scan of {@code packageOriginConfigs} that method already
     * does for its own union.
     */
    private record PackagesWithOriginConfigs(List<PackageCoordinate> coordinates,
            Map<PackageCoordinate, PackageOriginConfig> originConfigsByCoordinate) {}
    /** Internal working shape shared by the generic and container-backed branches of {@link
     * #listPackageVersions} before status/origin filtering and pagination are applied.
     * {@code publishedEpochSeconds} is {@code null} when nothing is known to order by. */
    private record PackageVersionEntry(String version, String revision, String status,
            Long publishedEpochSeconds, String originType, String externalConnectionName,
            String upstreamRepositoryName) {}
    public record AuthorizationToken(String token, long expirationEpochSeconds) {}
    /**
     * What a token stands for at its use: the account and Region it was issued under, and the caller it was issued to,
     * whose policies its uses are checked against under IAM enforcement (null where none was recorded).
     */
    public record AuthorizationTokenScope(String owner, String region, TokenCreator creator) {
        public AuthorizationTokenScope(String owner, String region) {
            this(owner, region, null);
        }
    }
    private record AuthorizationTokenRecord(String owner, String region, String domain, Instant expiration,
                                            TokenCreator creator) {}

    // ------------------------------------------------------------- package groups (views)

    public record PackageGroupOriginRestrictionView(String mode, String effectiveMode, String inheritedFromArn,
            String inheritedFromPattern, long repositoriesCount) {}
    public record PackageGroupDescriptionView(String arn, String pattern, String domainName, String domainOwner,
            long createdTime, String contactInfo, String description,
            Map<String, PackageGroupOriginRestrictionView> restrictions, String parentArn, String parentPattern) {}
    public record PackageGroupListResult(List<PackageGroupDescriptionView> packageGroups, String nextToken) {}
    public record ListAllowedRepositoriesForGroupResult(List<String> allowedRepositories, String nextToken) {}
    public record AssociatedPackageView(String format, String namespace, String packageName, String associationType) {}
    public record ListAssociatedPackagesResult(List<AssociatedPackageView> packages, String nextToken) {}
    public record GetAssociatedPackageGroupResult(PackageGroupDescriptionView packageGroup, String associationType) {}
    public record UpdatePackageGroupOriginConfigurationResult(PackageGroupDescriptionView packageGroup,
            Map<String, Map<String, List<String>>> allowedRepositoryUpdates) {}
    /** The most specific existing group whose pattern matches a package path, with how strongly
     * it matched; {@code null} fields are never used, {@link Optional#empty} models "no group in
     * this domain matches this package at all" (see {@link #findAssociatedGroup}'s own javadoc). */
    private record AssociatedGroupMatch(PackageGroup group, PackageGroupPatterns.MatchStrength strength) {}
    /** One restriction type's resolved mode for a group, and the ancestor it was inherited from
     * (if any) — see {@link #resolveEffectiveMode}'s own javadoc. */
    private record EffectiveModeResult(String mode, PackageGroup inheritedFrom) {}

    private final AccountAwareStorageBackend<CodeArtifactDomain> domains;
    private final AccountAwareStorageBackend<CodeArtifactRepository> repositories;
    private final AccountAwareStorageBackend<CodeArtifactPackageVersion> packageVersions;
    private final AccountAwareStorageBackend<PackageOriginConfig> packageOriginConfigs;
    private final Set<String> migratedOriginConfigAccounts = new HashSet<>();
    private final AccountAwareStorageBackend<PackageGroup> packageGroups;
    private final RegionResolver regionResolver;
    private final EmulatorConfig config;
    private final CodeArtifactSidecarRegistry sidecarRegistry;
    // Asset bytes never go through the JSON/WAL-backed `packageVersions` store (see PackageAsset's
    // @JsonIgnore content field): they're kept here instead, on disk in persistent/hybrid/wal mode
    // or in this map in memory mode, so a publish only ever rewrites metadata.
    private final boolean inMemory;
    private final Path assetRoot;
    private final ConcurrentHashMap<String, byte[]> memoryAssetStore = new ConcurrentHashMap<>();
    // Bearer tokens are ephemeral security material, not durable emulator state: kept in memory
    // only, the same way IamService keeps STS session credentials, regardless of storage mode.
    private final ConcurrentHashMap<String, AuthorizationTokenRecord> authorizationTokens = new ConcurrentHashMap<>();
    // A race guard, not emulator state a caller can ever observe directly: never persisted, and
    // never needs to survive a restart (an in-flight race can't span one either). See
    // currentContainerBackedPackageFence's own javadoc for what this protects against.
    private final ConcurrentHashMap<String, Long> containerBackedPackageDeletionFence = new ConcurrentHashMap<>();
    private final AtomicLong containerBackedPackageDeletionCounter = new AtomicLong();
    // Same race guard, scoped to one version instead of the whole package: see
    // currentContainerBackedVersionFence's own javadoc. Shares containerBackedPackageDeletionCounter
    // rather than a counter of its own, so a snapshot that compares equal at write time still proves
    // neither this version nor the whole package was removed in between, with a single scalar.
    private final ConcurrentHashMap<String, Long> containerBackedVersionDeletionFence = new ConcurrentHashMap<>();
    // Maven, npm, pypi, and nuget publishes go straight to their own sidecar and never create a
    // packageVersions record (see CONTAINER_BACKED_FORMATS), so DescribeDomain's assetSizeBytes
    // can't see their bytes by summing packageVersions the way it does for generic. Each format's
    // own proxy reports a successful, non-idempotent publish's size here instead, keyed exactly
    // like packageOriginConfigs (region/domain/repository/format/namespace/package, no version).
    // In memory only, like the fence above, not through StorageFactory: the Maven/npm/pypi/nuget
    // content these bytes count lives in the sidecar containers themselves, which do not survive
    // a Floci restart either (no volume attached, removed on shutdown; see this service's own
    // Known limitations doc). Persisting the count but not the content it describes would leave
    // a stale total surviving a restart for bytes that no longer exist anywhere, with nothing to
    // ever naturally clean it up; kept in memory instead, so a restart loses both together.
    private final ConcurrentHashMap<String, Long> containerBackedAssetBytes = new ConcurrentHashMap<>();
    // Keyed the same way as packageVersions (packageVersionKey): npm's per-version readme (from
    // the publish envelope, see recordPublishedPackageVersionReadme) and pypi's upload
    // "description" form field both land here, since neither sidecar can answer for either after
    // the fact (see getPackageVersionReadme's own javadoc). In memory only, like the fence and
    // containerBackedAssetBytes above and for the exact same reason: the Verdaccio/pypiserver
    // content a readme describes does not survive a Floci restart either (no volume attached,
    // removed on shutdown), so persisting the readme text but not the package version it
    // describes would leave it answering for a version that, after a restart, no longer exists
    // anywhere real.
    private final ConcurrentHashMap<String, String> packageVersionReadmes = new ConcurrentHashMap<>();
    // Keyed the same way as packageVersionReadmes (packageVersionKey), and in memory only for the
    // identical reason: a container-backed version's status/revision override describes content
    // that lives in the sidecar container itself (or, once Disposed, used to), which does not
    // survive a Floci restart either. generic needs no equivalent of this at all; its status and
    // revision already live directly on its own packageVersions record. Absent here means
    // "Published" (every container-backed version's implicit starting status; see
    // describeContainerBackedPackageVersion's own javadoc for why nothing ever lands one in
    // Unfinished the way a generic publish deliberately can) with its usual synthesized revision,
    // the same default {@link #listPackageVersions} and {@link #describeContainerBackedPackageVersion}
    // already assumed before this existed.
    private final ConcurrentHashMap<String, PackageVersionStatusOverride>
            containerBackedPackageVersionStatusOverrides = new ConcurrentHashMap<>();
    // containerBackedPackageVersionStatusOverrides' own keys are each one version's full escaped
    // packageVersionKey, which namespace/package/version segments containing ':' or '\' make
    // lossy to split back apart into "does this key belong to package X" (see escapeKeySegment's
    // own javadoc on why that escaping exists at all). This side index answers that question
    // directly instead: which raw version strings have an override, kept under the package's own
    // (version-free) key, so listPackageVersions can still report a version whose real sidecar
    // content Disposed already deleted (so the sidecar itself no longer lists it at all) without
    // ever parsing a stored key back into parts.
    private final ConcurrentHashMap<String, Set<String>> containerBackedOverriddenVersionsByPackage =
            new ConcurrentHashMap<>();
    // Raised by Greptile's review of this PR: a namespace-less format's own caller can have no
    // reliable package-version coordinate at all to look an override up by directly (a PyPI twine
    // upload's version form field is optional, and its name field is no more trustworthy without
    // one, since pypiserver indexes by the uploaded filename, never the form). This answers "which
    // package names in this one repository+format currently have any override at all", kept under
    // a (version- and package-free) repository+format key, so a caller with only a filename can
    // test it against every override that actually exists instead of trusting an unverified
    // coordinate. Only ever written for a namespace-less format: Maven's GAV path always supplies a
    // reliable version on its own, so it never needs this, and folding its own real namespace in
    // here too would risk two different namespaces' same-spelled package name colliding into one
    // entry for no caller that would ever need it.
    private final ConcurrentHashMap<String, Set<String>> containerBackedOverriddenPackagesByRepository =
            new ConcurrentHashMap<>();
    // Which public:* external connection a container-backed package version was first retained
    // from, keyed like packageVersionKey (so Maven, npm, pypi, and nuget claims never collide:
    // format is already part of the key). Claimed atomically, once per version (see
    // #claimRetainedVersionOrigin's own javadoc): AWS's own documented "checking asset origins"
    // rule is that a retained version's origin never changes once set, even if the repository's
    // external connection is later swapped for a different one, so later assets of the same
    // version fetched under a different connection must be rejected rather than mixed in.
    // Removed on DeletePackageVersions/DeletePackage/DeleteRepository, the same way every other
    // per-version/per-package/per-repository bookkeeping map here already is, so a coordinate
    // recreated under the same name never inherits a dead claim it would otherwise be stuck
    // behind. In memory only, like every other container-backed bookkeeping map here: the real
    // retained bytes live in the sidecar container itself, which has no attached volume and
    // does not survive a Floci restart either, so persisting this alone would leave it answering
    // for a version that, after a restart, no longer exists anywhere real.
    //
    // A plain name-to-connection map would let one in-flight attempt's own cleanup (nothing it
    // fetched panned out) remove a claim a second, still-in-flight attempt under the same
    // connection is still relying on, opening a window for a third attempt to claim the version
    // under a newly-swapped connection while the first is still mid-fetch. Each entry instead
    // counts how many attempts currently hold it and whether any of them ever actually wrote real
    // content (see RetainedVersionOriginClaim's own javadoc): the claim is only ever removed
    // once no attempt is left holding it and nothing was ever confirmed under it.
    private final ConcurrentHashMap<String, RetainedVersionOriginClaim> retainedVersionOriginConnections =
            new ConcurrentHashMap<>();

    // inFlightAttempts alone only protects one claim episode against its own sibling attempts.
    // If that whole episode is torn down (every attempt finishes, or the package/version is
    // deleted and the map entry removed outright) and a brand new episode is then claimed under
    // the exact same connection name, a stray finish call from the old episode, arriving late, is
    // indistinguishable from a legitimate finish for the new one: same key, same connection name.
    // episodeId, assigned fresh only when a claim is created from nothing, gives every episode
    // its own identity a same-named replacement can never share, so a finish call can only ever
    // affect the exact episode it was issued for.
    private final AtomicLong retainedVersionOriginEpisodeCounter = new AtomicLong();
    // Keeps the principals a domain or repository policy names by unique id; none outside a running emulator.
    private IamService iamService;

    /**
     * One version's current claim on {@code originName} (an external connection's name, or a
     * same-domain upstream repository's name, told apart by {@code originKind}), tagged with
     * {@code episodeId}: {@code inFlightAttempts} counts how many calls into {@link
     * #claimRetainedVersionOrigin} for this exact version and episode have not yet reached
     * their own matching {@link #finishRetainedVersionOriginAttempt} call, and {@code
     * confirmed} is {@code true} once any one of them actually wrote real content under this
     * claim. A claim is only ever removed by {@link #finishRetainedVersionOriginAttempt}
     * once {@code inFlightAttempts} reaches 0 <em>and</em> {@code confirmed} is still {@code
     * false}: as long as either holds, the source stays reserved, so a concurrent attempt
     * under a different source is refused outright rather than slipping in once a sibling
     * attempt's own cleanup happens to run first. {@code episodeId} is assigned fresh only when a
     * claim is created from nothing (never on an increment of an existing one), so a finish call
     * for an episode already torn down and replaced by a new one under the same source name
     * can never be mistaken for a finish of that new episode (see the field's own javadoc above).
     * {@code entryPoint} is where the version entered the domain, which is what the version's
     * origin reports (see {@link #entryPointThrough}).
     */
    private record RetainedVersionOriginClaim(String originName, RetentionOriginKind originKind,
            int inFlightAttempts, boolean confirmed, long episodeId, EntryPoint entryPoint) {
    }

    /**
     * Where a package version entered the domain, AWS's {@code DomainEntryPoint}: the external
     * connection it was fetched from, or the repository it was published to.
     */
    private record EntryPoint(RetentionOriginKind kind, String name) {
    }

    /**
     * The entry point of a version retained from {@code upstreamRepository}: the one its copy there
     * has when that copy was itself retained, from an external connection or from a repository
     * further up, and the upstream repository when the version was published there. A claim still
     * in flight there counts: the copy read from the upstream can be the one that claim just wrote,
     * before the attempt that wrote it confirms it. Read when the version is retained, and again
     * when its own claim is confirmed (see {@link #finishRetainedVersionOriginAttempt}), so a later
     * change at the upstream does not move it, as the retained version itself is not affected by
     * one.
     */
    private EntryPoint entryPointThrough(String owner, String region, String domain, String upstreamRepository,
            String format, String namespace, String packageName, String version) {
        RetainedVersionOriginClaim upstreamClaim = retainedVersionOriginConnections.get(ownerScopedKey(owner,
                packageVersionKey(region, domain, upstreamRepository, format, namespace,
                        accountingPackageName(format, packageName), normalizedContainerBackedVersion(format, version))));
        return upstreamClaim != null ? upstreamClaim.entryPoint()
                : new EntryPoint(RetentionOriginKind.UPSTREAM_REPOSITORY, upstreamRepository);
    }

    /**
     * {@code publishedEpochSeconds} is carried forward from whichever value was already true for
     * this version the first time it ever got an override (read from the sidecar's own {@link
     * RepositorySidecarManager#listPackageVersions} before anything happened to change its
     * status), not re-derived on every later transition: once {@code Disposed}, the sidecar no
     * longer has the version at all to ask, and even for {@code Archived}/{@code Unlisted} (whose
     * assets are not deleted), AWS's own definition of "package version revision" as covering a
     * version's metadata, not just its bytes, means its original publish time should not appear to
     * change just because a later status change happened to re-derive it from a sidecar that
     * coincidentally still has the same files.
     */
    /**
     * {@code pendingAssetNames} is the container-backed dispose counterpart to {@link
     * #applyGenericStatusChange}'s own per-asset {@code assets} map bookkeeping: every asset
     * still known to need real deletion for this version, updated right after each one's own
     * delete succeeds (see {@link #deleteContainerBackedVersionAssets}'s own javadoc). Always
     * {@code List.of()} for a non-disposing override (Archived/Unlisted/Published) or the
     * implicit default {@link #currentContainerBackedVersionStatus} synthesizes, never {@code
     * null}: there is nothing pending to track outside an actual dispose.
     *
     * <p>Raised by Greptile's review: {@code VerdaccioSidecarClient#deletePackageVersionAsset}'s
     * own real npm unpublish protocol (confirmed live, see its own javadoc) removes a version
     * from the packument <em>before</em> deleting its tarball, since Verdaccio's tarball-delete
     * endpoint requires the fresh revision token only the packument update produces; that
     * ordering cannot be reversed. Once that update lands, {@link
     * RepositorySidecarManager#listPackageVersionAssetNames} can no longer answer "what is left
     * to delete" for npm at all, even moments later, so a sidecar failure on the tarball delete
     * itself used to leave a retry seeing nothing pending and reporting success with the real
     * tarball still on disk. This field is what a retry now consults instead.
     */
    private record PackageVersionStatusOverride(String status, String revision, Long publishedEpochSeconds,
            List<String> pendingAssetNames) {}

    @Inject
    public CodeArtifactService(StorageFactory storageFactory, RegionResolver regionResolver, EmulatorConfig config,
                                ServiceConfigAccess serviceConfigAccess, CodeArtifactSidecarRegistry sidecarRegistry,
                                IamService iamService) {
        this(storageFactory, regionResolver, config, serviceConfigAccess, sidecarRegistry);
        this.iamService = iamService;
    }

    public CodeArtifactService(StorageFactory storageFactory, RegionResolver regionResolver, EmulatorConfig config,
                                ServiceConfigAccess serviceConfigAccess, CodeArtifactSidecarRegistry sidecarRegistry) {
        this(
                storageFactory.create("codeartifact", "codeartifact-domains.json",
                        new TypeReference<Map<String, CodeArtifactDomain>>() {}),
                storageFactory.create("codeartifact", "codeartifact-repositories.json",
                        new TypeReference<Map<String, CodeArtifactRepository>>() {}),
                storageFactory.create("codeartifact", "codeartifact-package-versions.json",
                        new TypeReference<Map<String, CodeArtifactPackageVersion>>() {}),
                storageFactory.create("codeartifact", "codeartifact-package-origin-configs.json",
                        new TypeReference<Map<String, PackageOriginConfig>>() {}),
                storageFactory.create("codeartifact", "codeartifact-package-groups.json",
                        new TypeReference<Map<String, PackageGroup>>() {}),
                regionResolver, config,
                "memory".equals(serviceConfigAccess.storageMode("codeartifact")),
                Path.of(config.storage().persistentPath()).resolve(ASSET_STORAGE_DIR),
                sidecarRegistry);
    }

    /** Package-private constructor for testing. */
    CodeArtifactService(AccountAwareStorageBackend<CodeArtifactDomain> domains,
                         AccountAwareStorageBackend<CodeArtifactRepository> repositories,
                         AccountAwareStorageBackend<CodeArtifactPackageVersion> packageVersions,
                         AccountAwareStorageBackend<PackageOriginConfig> packageOriginConfigs,
                         AccountAwareStorageBackend<PackageGroup> packageGroups,
                         RegionResolver regionResolver, EmulatorConfig config,
                         boolean inMemory, Path assetRoot, CodeArtifactSidecarRegistry sidecarRegistry) {
        this.domains = domains;
        this.repositories = repositories;
        this.packageVersions = packageVersions;
        this.packageOriginConfigs = packageOriginConfigs;
        this.packageGroups = packageGroups;
        this.regionResolver = regionResolver;
        this.config = config;
        this.sidecarRegistry = sidecarRegistry;
        this.inMemory = inMemory;
        this.assetRoot = assetRoot;
        if (!inMemory) {
            try {
                Files.createDirectories(assetRoot);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to create CodeArtifact asset data directory: " + assetRoot, e);
            }
        }
    }

    // ---------------------------------------------------------------- domains

    public synchronized DomainView createDomain(String region, String domain, String encryptionKey,
                                                 Map<String, String> tags) {
        validateDomainName(domain);
        String owner = regionResolver.getAccountId();
        String key = domainKey(region, domain);
        if (domains.getForAccount(owner, key).isPresent()) {
            throw conflict("Domain with name '" + domain + "' already exists.", domain, "domain");
        }
        if (domainCountForAccount(owner, region) >= MAX_DOMAINS_PER_ACCOUNT) {
            throw new AwsException("ServiceQuotaExceededException",
                    "An AWS account can have a maximum of " + MAX_DOMAINS_PER_ACCOUNT + " domains.", 402,
                    resourceFields(domain, "domain"));
        }
        CodeArtifactDomain d = new CodeArtifactDomain();
        d.setName(domain);
        d.setOwner(owner);
        d.setRegion(region);
        d.setArn(regionResolver.buildArn("codeartifact", region, "domain/" + domain));
        d.setEncryptionKey(encryptionKey != null ? encryptionKey
                : regionResolver.buildArn("kms", region, "alias/aws/codeartifact"));
        d.setCreatedTime(Instant.now().getEpochSecond());
        d.setTags(validateTags(tags, Map.of(), domain, "domain"));
        domains.putForAccount(owner, key, d);
        try {
            packageGroups.putForAccount(owner, packageGroupKey(region, domain, ROOT_PACKAGE_GROUP),
                    rootPackageGroup(owner, d));
        } catch (RuntimeException e) {
            // A domain left without its root would refuse the retry as a duplicate.
            domains.deleteForAccount(owner, key);
            throw e;
        }
        return new DomainView(d, 0, 0L);
    }

    /**
     * The root package group a domain is created with. "Every domain in CodeArtifact automatically contains a root
     * package group", which "allows package versions to enter repositories in the domain from all origin types by
     * default": each of its restrictions is {@code ALLOW} rather than {@code INHERIT}, as it has no parent to inherit
     * from, and a group under it inherits from it. Its description is the one CodeArtifact gives it.
     */
    private PackageGroup rootPackageGroup(String owner, CodeArtifactDomain d) {
        String arn = regionResolver.buildArn("codeartifact", d.getRegion(), owner,
                "package-group/" + d.getName() + encodedPattern(ROOT_PACKAGE_GROUP));
        PackageGroup root = new PackageGroup(ROOT_PACKAGE_GROUP, arn, d.getName(), owner, d.getRegion(), null,
                ROOT_PACKAGE_GROUP_DESCRIPTION, d.getCreatedTime());
        Map<String, PackageGroupRestriction> restrictions = new LinkedHashMap<>();
        PACKAGE_GROUP_RESTRICTION_TYPES.forEach(type ->
                restrictions.put(type, new PackageGroupRestriction("ALLOW", new ArrayList<>())));
        root.setRestrictions(restrictions);
        return root;
    }

    /**
     * Gives every stored domain without one its root package group, for a domain stored by a release that did not
     * create the group with it. Run once storage is loaded.
     */
    public synchronized void seedRootPackageGroups() {
        for (AccountAwareStorageBackend.AccountEntry<CodeArtifactDomain> entry
                : domains.scanAllAccountEntries(k -> true)) {
            CodeArtifactDomain d = entry.value();
            String key = packageGroupKey(d.getRegion(), d.getName(), ROOT_PACKAGE_GROUP);
            if (packageGroups.getForAccount(entry.accountId(), key).isEmpty()) {
                packageGroups.putForAccount(entry.accountId(), key, rootPackageGroup(entry.accountId(), d));
            }
        }
    }

    /**
     * A missing domain fails with {@code ResourceNotFoundException} (404), which is what AWS
     * returns even though the API reference leaves it out of DeleteDomain's error list.
     */
    public synchronized DomainView deleteDomain(String region, String domain, String domainOwner) {
        String owner = effectiveOwner(domainOwner);
        String key = domainKey(region, domain);
        CodeArtifactDomain d = requireDomain(owner, key, domain);
        int repoCount = repositoryCountForDomain(owner, region, domain);
        if (repoCount > 0) {
            throw conflict("Domain '" + domain + "' contains repositories and cannot be deleted "
                    + "until they are deleted.", domain, "domain");
        }
        domains.deleteForAccount(owner, key);
        // Unlike packageOriginConfigs/packageVersions (repository-scoped, already cleaned up by
        // deleteRepository above this point in the call chain), package groups are domain-scoped
        // and outlive every repository in the domain being gone: without this, a domain deleted
        // and recreated under the same name would inherit the previous one's package groups,
        // including a PUBLISH/EXTERNAL_UPSTREAM BLOCK that would reject a publish or retention
        // with no way for the caller to know why, and creating a group under an old pattern would
        // fail as a duplicate.
        String groupPrefix = region + "::" + domain + "::";
        packageGroups.keysForAccount(owner).stream()
                .filter(k -> k.startsWith(groupPrefix))
                .forEach(k -> packageGroups.deleteForAccount(owner, k));
        return new DomainView(d, 0, 0L);
    }

    /** The policy document of the domain of that name {@code account} holds in the Region; empty for none. */
    public Optional<String> domainPolicyDocument(String account, String region, String domain) {
        return domains.getForAccount(account, domainKey(region, domain))
                .filter(d -> d.getPolicyDocument() != null)
                .map(d -> policyAsKept(d.getPolicyDocument(), d.getPolicyPrincipalIds()));
    }

    /** The policy document of the repository of that name {@code account} holds in the domain; empty for none. */
    public Optional<String> repositoryPolicyDocument(String account, String region, String domain, String repository) {
        return repositories.getForAccount(account, repositoryKey(region, domain, repository))
                .filter(r -> r.getPolicyDocument() != null)
                .map(r -> policyAsKept(r.getPolicyDocument(), r.getPolicyPrincipalIds()));
    }

    /** Package-private for tests: the IAM that keeps the principals a domain or repository policy names by id. */
    void useIamService(IamService iamService) {
        this.iamService = iamService;
    }

    /** The unique id {@code policy} keeps each role or user it names by, as IAM reads them as it is saved. */
    private Map<String, String> keptPolicyPrincipals(String policy) {
        return iamService == null ? null : iamService.keptPolicyPrincipals(policy);
    }

    /**
     * {@code policy} as it is shown and decided, by the ids it {@code kept}: a role or user deleted since by its unique
     * id, as the IAM User Guide says "the principal ID appears in resource-based policies".
     */
    private String policyAsKept(String policy, Map<String, String> kept) {
        return iamService == null ? policy : iamService.resourcePolicyAsKept(policy, kept);
    }

    public DomainView describeDomain(String region, String domain, String domainOwner) {
        String owner = effectiveOwner(domainOwner);
        CodeArtifactDomain d = requireDomain(owner, domainKey(region, domain), domain);
        return new DomainView(d, repositoryCountForDomain(owner, region, domain),
                assetSizeBytesForDomain(owner, region, domain));
    }

    public PaginatedResult<DomainView> listDomains(String region, Integer maxResults, String nextToken) {
        String owner = regionResolver.getAccountId();
        List<CodeArtifactDomain> matching = domains.scanForAccount(owner, k -> k.startsWith(region + "::"));
        PaginatedResult<CodeArtifactDomain> page = Pagination.paginate(matching, CodeArtifactDomain::getName,
                maxResults, nextToken, 100, 1000, "ValidationException");
        // DomainSummary (what ListDomains actually returns) has no assetSizeBytes field at all on
        // real AWS, unlike DomainDescription; 0 here is never observed by a caller, same as
        // repositoryCount would be if DomainSummary carried one.
        List<DomainView> views = page.items().stream()
                .map(d -> new DomainView(d, repositoryCountForDomain(owner, region, d.getName()), 0L))
                .toList();
        return new PaginatedResult<>(views, page.nextToken());
    }

    public synchronized ResourcePolicy putDomainPermissionsPolicy(String region, String domain, String domainOwner,
                                                                   String policyDocument, String policyRevision) {
        String owner = effectiveOwner(domainOwner);
        String key = domainKey(region, domain);
        CodeArtifactDomain d = requireDomain(owner, key, domain);
        checkRevision(d.getPolicyRevision(), policyRevision, domain, "domain");
        validatePolicyDocument(policyDocument);
        d.setPolicyDocument(policyDocument);
        d.setPolicyPrincipalIds(keptPolicyPrincipals(policyDocument));
        d.setPolicyRevision(newRevision());
        domains.putForAccount(owner, key, d);
        return new ResourcePolicy(d.getArn(), d.getPolicyRevision(),
                policyAsKept(d.getPolicyDocument(), d.getPolicyPrincipalIds()));
    }

    public ResourcePolicy getDomainPermissionsPolicy(String region, String domain, String domainOwner) {
        String owner = effectiveOwner(domainOwner);
        CodeArtifactDomain d = requireDomain(owner, domainKey(region, domain), domain);
        if (d.getPolicyDocument() == null) {
            throw notFound("No resource policy is associated with domain '" + domain + "'.", domain, "domain");
        }
        return new ResourcePolicy(d.getArn(), d.getPolicyRevision(),
                policyAsKept(d.getPolicyDocument(), d.getPolicyPrincipalIds()));
    }

    public synchronized ResourcePolicy deleteDomainPermissionsPolicy(String region, String domain, String domainOwner,
                                                                      String policyRevision) {
        String owner = effectiveOwner(domainOwner);
        String key = domainKey(region, domain);
        CodeArtifactDomain d = requireDomain(owner, key, domain);
        if (d.getPolicyDocument() == null) {
            throw notFound("No resource policy is associated with domain '" + domain + "'.", domain, "domain");
        }
        checkRevision(d.getPolicyRevision(), policyRevision, domain, "domain");
        ResourcePolicy removed = new ResourcePolicy(d.getArn(), d.getPolicyRevision(),
                policyAsKept(d.getPolicyDocument(), d.getPolicyPrincipalIds()));
        d.setPolicyDocument(null);
        d.setPolicyPrincipalIds(null);
        d.setPolicyRevision(null);
        domains.putForAccount(owner, key, d);
        return removed;
    }

    // ------------------------------------------------------------ repositories

    public synchronized CodeArtifactRepository createRepository(String region, String domain, String domainOwner,
                                                                  String repository, String description,
                                                                  List<String> upstreams, Map<String, String> tags) {
        validateRepositoryName(repository);
        String owner = effectiveOwner(domainOwner);
        requireDomain(owner, domainKey(region, domain), domain);
        String key = repositoryKey(region, domain, repository);
        if (repositories.getForAccount(owner, key).isPresent()) {
            throw conflict("Repository with name '" + repository + "' already exists in domain '" + domain + "'.",
                    repository, "repository");
        }
        if (repositoryCountForDomain(owner, region, domain) >= MAX_REPOSITORIES_PER_DOMAIN) {
            throw new AwsException("ServiceQuotaExceededException",
                    "A domain can have a maximum of " + MAX_REPOSITORIES_PER_DOMAIN + " repositories.", 402,
                    resourceFields(repository, "repository"));
        }
        validateUpstreams(owner, region, domain, repository, upstreams);
        validateDescription(description);

        CodeArtifactRepository r = new CodeArtifactRepository();
        r.setName(repository);
        r.setDomainName(domain);
        r.setDomainOwner(owner);
        r.setAdministratorAccount(regionResolver.getAccountId());
        r.setRegion(region);
        r.setArn(regionResolver.buildArn("codeartifact", region, repositoryResource(domain, repository)));
        r.setDescription(description);
        r.setUpstreams(upstreams != null ? new ArrayList<>(upstreams) : new ArrayList<>());
        r.setCreatedTime(Instant.now().getEpochSecond());
        r.setTags(validateTags(tags, Map.of(), repository, "repository"));
        // A bare UUID per container-backed format, not a domain/repository-derived name:
        // Reposilite rejects any repository id over 64 characters, and CodeArtifact domain (max
        // 50) and repository (max 100) names can easily exceed that combined. Each id is purely
        // internal and never surfaced by the public API, so readability doesn't matter here, only
        // fitting the limit and staying unique per creation, so a repository deleted and recreated
        // under the same name never inherits the previous one's sidecar-side content.
        Map<String, String> sidecarContainerIds = new LinkedHashMap<>();
        for (String format : CONTAINER_BACKED_FORMATS) {
            sidecarContainerIds.put(format, newRevision());
        }
        r.setSidecarContainerIds(sidecarContainerIds);
        repositories.putForAccount(owner, key, r);
        return r;
    }

    public synchronized CodeArtifactRepository deleteRepository(String region, String domain, String domainOwner,
                                                                  String repository) {
        requireNonBlank(domain, "domain");
        String owner = effectiveOwner(domainOwner);
        String key = repositoryKey(region, domain, repository);
        CodeArtifactRepository r = requireRepository(owner, key, repository);
        repositories.deleteForAccount(owner, key);
        // Best-effort: the metadata delete above already committed, matching real CodeArtifact's
        // own DeleteRepository (synchronous and always succeeds once the repository exists; actual
        // content cleanup is an internal detail never exposed to the caller). A sidecar that is
        // unreachable when this runs must not turn an already-successful delete into a 500, and
        // must not leave the repository stuck: a retry would just 404, since the record above is
        // already gone.
        releaseSidecarStorage(r, domain, repository);
        // packageOriginConfigs is keyed by name (region/domain/repository/format/namespace/package),
        // unlike sidecarContainerIds, which createRepository deliberately assigns a fresh id for on
        // every creation so a repository recreated under the same name never inherits the previous
        // one's sidecar content. Without this, the same recreated-under-the-same-name repository
        // would still inherit any package's stored publish/upstream restrictions, including a
        // publish:BLOCK that would reject a publish with no way for the caller to know why.
        String originPrefix = region + "::" + domain + "::" + repository + "::";
        packageOriginConfigs.keysForAccount(owner).stream()
                .filter(k -> k.startsWith(originPrefix))
                .forEach(k -> packageOriginConfigs.deleteForAccount(owner, k));
        // Keyed the same way: without this, a repository recreated under the same name would
        // inherit the previous one's Maven/npm/pypi/nuget byte counts into DescribeDomain's total.
        String ownerScopedOriginPrefix = ownerScopedKey(owner, originPrefix);
        containerBackedAssetBytes.keySet().stream()
                .filter(k -> k.startsWith(ownerScopedOriginPrefix))
                .toList()
                .forEach(containerBackedAssetBytes::remove);
        // packageVersions (generic-format metadata and asset bytes) is keyed the same way too, and
        // was never cleaned up here before assetSizeBytesForDomain existed to notice: without
        // this, a repository recreated under this same name would inherit every generic package
        // version the previous one ever had, resurfacing through DescribePackageVersion,
        // GetPackageVersionAsset, and DescribeDomain's own total alike. Deletes each version's own
        // asset content too, the same way deletePackage already does for one package at a time.
        for (CodeArtifactPackageVersion pv : packageVersions.scanForAccount(owner, k -> k.startsWith(originPrefix))) {
            String versionKey = packageVersionKey(region, domain, repository, pv.getFormat(), pv.getNamespace(),
                    pv.getPackageName(), pv.getVersion());
            packageVersions.deleteForAccount(owner, versionKey);
            for (PackageAsset asset : pv.getAssets().values()) {
                try {
                    deleteAssetContent(owner, versionKey, asset.getName());
                } catch (UncheckedIOException e) {
                    LOG.warnv(e, "Could not delete CodeArtifact asset file for {0}/{1}: {2}", versionKey,
                            asset.getName(), e.getMessage());
                }
            }
        }
        // Same reasoning, same prefix: packageVersionReadmes is also keyed by name
        // (region/domain/repository/format/namespace/package/version), not a freshly minted id, so
        // a pypi/npm package republished to a repository recreated under this same name must not
        // inherit a readme captured for a version with the same coordinates under the deleted
        // repository.
        packageVersionReadmes.keySet().stream()
                .filter(k -> k.startsWith(ownerScopedOriginPrefix))
                .toList()
                .forEach(packageVersionReadmes::remove);
        // Same reasoning, same prefix, for the status overrides updatePackageVersionsStatus/
        // disposePackageVersions write: a repository recreated under this same name must not
        // inherit a previous Disposed/Archived/Unlisted override for a version with the same
        // coordinates, and the per-package side index that names which versions have one must be
        // cleaned up right alongside it so the two never drift apart (see
        // writeContainerBackedStatusOverride's own javadoc).
        containerBackedPackageVersionStatusOverrides.keySet().stream()
                .filter(k -> k.startsWith(ownerScopedOriginPrefix))
                .toList()
                .forEach(containerBackedPackageVersionStatusOverrides::remove);
        containerBackedOverriddenVersionsByPackage.keySet().stream()
                .filter(k -> k.startsWith(ownerScopedOriginPrefix))
                .toList()
                .forEach(containerBackedOverriddenVersionsByPackage::remove);
        containerBackedOverriddenPackagesByRepository.keySet().stream()
                .filter(k -> k.startsWith(ownerScopedOriginPrefix))
                .toList()
                .forEach(containerBackedOverriddenPackagesByRepository::remove);
        // Same reasoning, same prefix: a repository recreated under this same name must not
        // inherit a previous retention's claimed origin for a version with the same coordinates,
        // or a real, freshly configured external connection on the new repository would be
        // wrongly refused for mixing with a connection that belonged to the deleted one.
        retainedVersionOriginConnections.keySet().stream()
                .filter(k -> k.startsWith(ownerScopedOriginPrefix))
                .toList()
                .forEach(retainedVersionOriginConnections::remove);
        return r;
    }

    /**
     * Generic over whatever formats a repository actually has sidecar ids for: adding the next
     * format's sidecar needs no change here, only a new {@link RepositorySidecarManager}
     * implementation that {@link CodeArtifactSidecarRegistry} discovers.
     */
    private void releaseSidecarStorage(CodeArtifactRepository r, String domain, String repository) {
        r.getSidecarContainerIds().forEach((format, containerId) ->
                sidecarRegistry.forFormat(format).ifPresent(manager -> {
                    try {
                        manager.release(containerId);
                    } catch (RuntimeException e) {
                        LOG.warnv(e, "Failed to release {0} sidecar storage for repository {1}/{2}: {3}",
                                format, domain, repository, e.getMessage());
                    }
                }));
    }

    public CodeArtifactRepository describeRepository(String region, String domain, String domainOwner,
                                                       String repository) {
        requireNonBlank(domain, "domain");
        String owner = effectiveOwner(domainOwner);
        return requireRepository(owner, repositoryKey(region, domain, repository), repository);
    }

    /**
     * A sidecar container id for one format is assigned at {@link #createRepository}, but a
     * repository persisted before that format's proxy existed has none; backfills it lazily on
     * first use of that format rather than leaving every caller handle a missing entry it can
     * otherwise never see. {@code format} is expected to be one of
     * {@link #CONTAINER_BACKED_FORMATS}, though nothing here enforces that: an unlisted format
     * simply gets its own id assigned the same way.
     */
    public synchronized String ensureFormatContainerId(String format, String region, String domain,
                                                         String domainOwner, String repository) {
        String owner = effectiveOwner(domainOwner);
        String key = repositoryKey(region, domain, repository);
        CodeArtifactRepository r = requireRepository(owner, key, repository);
        String id = r.getSidecarContainerIds().get(format);
        if (id == null) {
            id = newRevision();
            Map<String, String> sidecarContainerIds = new LinkedHashMap<>(r.getSidecarContainerIds());
            sidecarContainerIds.put(format, id);
            r.setSidecarContainerIds(sidecarContainerIds);
            repositories.putForAccount(owner, key, r);
        }
        return id;
    }

    /**
     * {@link #ensureFormatContainerId} plus {@link RepositorySidecarManager#beginUse}, both under
     * this same {@code synchronized} monitor {@link #deleteRepository} also holds for its own
     * sidecar cleanup, so a delete can never run its cleanup in the gap between resolving
     * {@code repoId} and registering use of it. Used by every caller of {@link
     * #ensureFormatContainerId} whose sidecar call is bracketed by {@code beginUse}/{@code
     * endUse}. Exposed so the npm data plane can register use under this service's lock
     * before its asynchronous fetch starts.
     */
    public synchronized String resolveContainerIdAndBeginUse(String format, String region, String domain,
            String domainOwner, String repository, RepositorySidecarManager manager) {
        String id = ensureFormatContainerId(format, region, domain, domainOwner, repository);
        manager.registerRepository(id);
        manager.beginUse(id);
        return id;
    }

    private void endSidecarUse(RepositorySidecarManager manager, String repoId) {
        manager.endUse(repoId);
    }

    public synchronized CodeArtifactRepository updateRepository(String region, String domain, String domainOwner,
                                                                  String repository, String description,
                                                                  List<String> upstreams) {
        requireNonBlank(domain, "domain");
        String owner = effectiveOwner(domainOwner);
        String key = repositoryKey(region, domain, repository);
        CodeArtifactRepository r = requireRepository(owner, key, repository);
        validateDescription(description);
        if (upstreams != null) {
            if (!upstreams.isEmpty() && !r.getExternalConnections().isEmpty()) {
                throw conflict("Repository '" + repository + "' has an external connection; "
                        + "a repository cannot have both an external connection and upstream repositories.",
                        repository, "repository");
            }
            validateUpstreams(owner, region, domain, repository, upstreams);
            r.setUpstreams(new ArrayList<>(upstreams));
        }
        if (description != null) {
            r.setDescription(description);
        }
        repositories.putForAccount(owner, key, r);
        return r;
    }

    public PaginatedResult<CodeArtifactRepository> listRepositories(String region, String repositoryPrefix,
                                                                      Integer maxResults, String nextToken) {
        String owner = regionResolver.getAccountId();
        List<CodeArtifactRepository> matching = repositories.scanForAccount(owner, k -> k.startsWith(region + "::"))
                .stream()
                .filter(r -> repositoryPrefix == null || r.getName().startsWith(repositoryPrefix))
                .toList();
        return Pagination.paginate(matching, r -> r.getDomainName() + "::" + r.getName(),
                maxResults, nextToken, 100, 1000, "ValidationException");
    }

    public PaginatedResult<CodeArtifactRepository> listRepositoriesInDomain(String region, String domain,
                                                                             String domainOwner,
                                                                             String administratorAccount,
                                                                             String repositoryPrefix,
                                                                             Integer maxResults, String nextToken) {
        String owner = effectiveOwner(domainOwner);
        requireDomain(owner, domainKey(region, domain), domain);
        List<CodeArtifactRepository> matching = repositories
                .scanForAccount(owner, k -> k.startsWith(region + "::" + domain + "::"))
                .stream()
                .filter(r -> repositoryPrefix == null || r.getName().startsWith(repositoryPrefix))
                .filter(r -> administratorAccount == null || administratorAccount.equals(r.getAdministratorAccount()))
                .toList();
        return Pagination.paginate(matching, CodeArtifactRepository::getName,
                maxResults, nextToken, 100, 1000, "ValidationException");
    }

    public String getRepositoryEndpoint(String region, String domain, String domainOwner, String repository,
                                         String format, String endpointType) {
        if (format == null || !PACKAGE_FORMATS.contains(format)) {
            throw validation("format must be one of " + PACKAGE_FORMATS + ".");
        }
        if (endpointType != null && !ENDPOINT_TYPES.contains(endpointType)) {
            throw validation("endpointType must be one of " + ENDPOINT_TYPES + ".");
        }
        requireNonBlank(domain, "domain");
        String owner = effectiveOwner(domainOwner);
        requireRepository(owner, repositoryKey(region, domain, repository), repository);
        return config.effectiveBaseUrl() + "/codeartifact/" + format + "/" + domain + "/" + repository + "/";
    }

    public synchronized ResourcePolicy putRepositoryPermissionsPolicy(String region, String domain,
                                                                       String domainOwner, String repository,
                                                                       String policyDocument, String policyRevision) {
        requireNonBlank(domain, "domain");
        String owner = effectiveOwner(domainOwner);
        String key = repositoryKey(region, domain, repository);
        CodeArtifactRepository r = requireRepository(owner, key, repository);
        checkRevision(r.getPolicyRevision(), policyRevision, repository, "repository");
        validatePolicyDocument(policyDocument);
        r.setPolicyDocument(policyDocument);
        r.setPolicyPrincipalIds(keptPolicyPrincipals(policyDocument));
        r.setPolicyRevision(newRevision());
        repositories.putForAccount(owner, key, r);
        return new ResourcePolicy(r.getArn(), r.getPolicyRevision(),
                policyAsKept(r.getPolicyDocument(), r.getPolicyPrincipalIds()));
    }

    public ResourcePolicy getRepositoryPermissionsPolicy(String region, String domain, String domainOwner,
                                                          String repository) {
        requireNonBlank(domain, "domain");
        String owner = effectiveOwner(domainOwner);
        CodeArtifactRepository r = requireRepository(owner, repositoryKey(region, domain, repository), repository);
        if (r.getPolicyDocument() == null) {
            throw notFound("No resource policy is associated with repository '" + repository + "'.",
                    repository, "repository");
        }
        return new ResourcePolicy(r.getArn(), r.getPolicyRevision(),
                policyAsKept(r.getPolicyDocument(), r.getPolicyPrincipalIds()));
    }

    public synchronized ResourcePolicy deleteRepositoryPermissionsPolicy(String region, String domain,
                                                                          String domainOwner, String repository,
                                                                          String policyRevision) {
        requireNonBlank(domain, "domain");
        String owner = effectiveOwner(domainOwner);
        String key = repositoryKey(region, domain, repository);
        CodeArtifactRepository r = requireRepository(owner, key, repository);
        if (r.getPolicyDocument() == null) {
            throw notFound("No resource policy is associated with repository '" + repository + "'.",
                    repository, "repository");
        }
        checkRevision(r.getPolicyRevision(), policyRevision, repository, "repository");
        ResourcePolicy removed = new ResourcePolicy(r.getArn(), r.getPolicyRevision(),
                policyAsKept(r.getPolicyDocument(), r.getPolicyPrincipalIds()));
        r.setPolicyDocument(null);
        r.setPolicyPrincipalIds(null);
        r.setPolicyRevision(null);
        repositories.putForAccount(owner, key, r);
        return removed;
    }

    public synchronized CodeArtifactRepository associateExternalConnection(String region, String domain,
                                                                            String domainOwner, String repository,
                                                                            String externalConnection) {
        String format = EXTERNAL_CONNECTIONS.get(externalConnection);
        if (format == null) {
            throw validation("externalConnection must be one of " + EXTERNAL_CONNECTIONS.keySet() + ".");
        }
        requireNonBlank(domain, "domain");
        String owner = effectiveOwner(domainOwner);
        String key = repositoryKey(region, domain, repository);
        CodeArtifactRepository r = requireRepository(owner, key, repository);
        if (!r.getExternalConnections().isEmpty()) {
            throw conflict("Repository '" + repository + "' already has an external connection; "
                    + "a repository can only have one.", repository, "repository");
        }
        if (!r.getUpstreams().isEmpty()) {
            throw conflict("Repository '" + repository + "' has upstream repositories; "
                    + "a repository cannot have both an external connection and upstream repositories.",
                    repository, "repository");
        }
        List<ExternalConnection> connections = new ArrayList<>(r.getExternalConnections());
        connections.add(new ExternalConnection(externalConnection, format, "Available"));
        r.setExternalConnections(connections);
        repositories.putForAccount(owner, key, r);
        return r;
    }

    public synchronized CodeArtifactRepository disassociateExternalConnection(String region, String domain,
                                                                               String domainOwner, String repository,
                                                                               String externalConnection) {
        requireNonBlank(domain, "domain");
        String owner = effectiveOwner(domainOwner);
        String key = repositoryKey(region, domain, repository);
        CodeArtifactRepository r = requireRepository(owner, key, repository);
        List<ExternalConnection> connections = new ArrayList<>(r.getExternalConnections());
        boolean removed = connections.removeIf(ec -> ec.getExternalConnectionName().equals(externalConnection));
        if (!removed) {
            throw notFound("Repository '" + repository + "' has no external connection named '"
                    + externalConnection + "'.", repository, "repository");
        }
        r.setExternalConnections(connections);
        repositories.putForAccount(owner, key, r);
        return r;
    }

    // ------------------------------------------------------- package versions

    public PublishPackageVersionResult publishPackageVersion(String region, String domain,
            String domainOwner, String repository, String format, String namespace, String packageName,
            String version, String assetName, String assetSha256, String unfinishedParam, byte[] content) {
        byte[] assetContent = content != null ? content : new byte[0];
        return publishPackageVersion(region, domain, domainOwner, repository, format, namespace, packageName,
                version, assetName, assetSha256, unfinishedParam, new ByteArrayInputStream(assetContent));
    }

    /**
     * {@code byte[]}-taking sibling's own streamed real implementation: every production caller
     * (the generic {@code PublishPackageVersion} controller route) goes through this one, for an
     * asset too large to ever hold as a single {@code byte[]} (~2 GiB, the JVM array limit) the
     * way the one above still does. Staging the body to disk and digesting it (the only genuinely
     * slow part of a large publish) happens here, outside this method's own lock, so a multi-GB
     * upload does not serialize every other CodeArtifact operation for as long as it takes to
     * read; {@link #publishPackageVersionLocked} then does the fast, lock-protected decision and
     * write against the already-staged file and already-computed hashes.
     */
    public PublishPackageVersionResult publishPackageVersion(String region, String domain,
            String domainOwner, String repository, String format, String namespace, String packageName,
            String version, String assetName, String assetSha256, String unfinishedParam, InputStream body) {
        if (!"generic".equals(format)) {
            throw validation("format must be 'generic'; PublishPackageVersion only supports the generic "
                    + "package format.");
        }
        validateAssetName(assetName);
        if (assetSha256 == null || !SigV4RequestValidator.isSha256Hex(assetSha256)) {
            throw validation("assetSHA256 is required and must be a 64-character SHA-256 hex digest.");
        }
        // Raised by Qodo's review of this PR: these are cheap, request-only checks with no
        // dependency on the upload itself, so running them before staging+digesting (up to 5 GB,
        // the only genuinely slow part of this method) rejects a malformed coordinate or a
        // request aimed at a nonexistent repository immediately, instead of only after paying for
        // the full staging cost first. publishPackageVersionLocked has exactly one caller (this
        // method), so this is a move, not a duplicate: the repository/domain checks that still
        // need the lock stay there.
        validatePackageToken("package", packageName);
        validatePackageToken("packageVersion", version);
        if (namespace != null) {
            validatePackageToken("namespace", namespace);
        }
        AssetUpload upload;
        try {
            AssetDigestingInputStream digesting = new AssetDigestingInputStream(body, MAX_ASSET_FILE_SIZE_BYTES);
            Path staged = stageAssetBody(digesting);
            upload = new AssetUpload(staged, digesting.size(), digesting.hashesHex());
        } catch (AssetDigestingInputStream.AssetTooLargeException e) {
            throw new AwsException("ServiceQuotaExceededException",
                    "The maximum asset file size is 5 Gigabytes.", 402,
                    resourceFields(assetName, "asset"));
        }
        try {
            return publishPackageVersionLocked(region, domain, domainOwner, repository, format, namespace,
                    packageName, version, assetName, assetSha256, unfinishedParam, upload);
        } finally {
            // A no-op when the write below already moved this same file into place: deleting an
            // already-moved path is simply not there to delete.
            deleteStagedAssetBody(upload.content());
        }
    }

    /** {@link #publishPackageVersion(String, String, String, String, String, String, String, String, String,
     * String, String, InputStream)}'s own already-staged, already-digested upload. */
    private record AssetUpload(Path content, long size, Map<String, String> hashes) {}

    private synchronized PublishPackageVersionResult publishPackageVersionLocked(String region, String domain,
            String domainOwner, String repository, String format, String namespace, String packageName,
            String version, String assetName, String assetSha256, String unfinishedParam, AssetUpload upload) {
        boolean unfinished = parseBoolean(unfinishedParam);
        String actualSha256 = upload.hashes().get("SHA-256");
        if (!assetSha256.equalsIgnoreCase(actualSha256)) {
            throw validation("assetSHA256 does not match the SHA-256 hash of the uploaded content.");
        }

        requireNonBlank(domain, "domain");
        String owner = effectiveOwner(domainOwner);
        requireRepository(owner, repositoryKey(region, domain, repository), repository);
        // A caller-configured publish:BLOCK (see PutPackageOriginConfiguration) gates the whole
        // operation before any idempotency check below, the same way a real prerequisite failure
        // would: a retry of already-published bytes is still a PublishPackageVersion call, and
        // AWS's own documented behavior ("version 1.2 cannot be published" once Publish is set to
        // Block) draws no bytes-already-match exception to it.
        requireDirectPublishAllowed(owner, region, domain, repository, format, namespace, packageName);
        String key = packageVersionKey(region, domain, repository, format, namespace, packageName, version);

        CodeArtifactPackageVersion pv = packageVersions.getForAccount(owner, key).orElse(null);
        // The User Guide draws an explicit, asymmetric line here: Archived ("you cannot use a
        // package manager or build tool to re-publish an Archived package version because it is
        // still present in the repository") and Disposed ("the package version can no longer be
        // used because the assets have been deleted") are both unconditionally blocked, with no
        // byte-identical exception stated for either, unlike DeletePackageVersions, whose own doc
        // explicitly says the freed coordinate can be "freely re-published." Without this check,
        // the fallthrough below would treat either status exactly like a brand new version and
        // let a publish silently resurrect it, undoing updatePackageVersionsStatus/
        // disposePackageVersions.
        if (pv != null && ("Archived".equals(pv.getStatus()) || "Disposed".equals(pv.getStatus()))) {
            throw conflict("Package version '" + version + "' of package '" + packageName + "' is "
                    + pv.getStatus() + " and cannot be republished.", version, "package-version");
        }
        // Unlisted only hides a version from listings; its assets stay downloadable and the User
        // Guide never says republishing it is blocked the way it does for Archived/Disposed. Folds
        // it into the same idempotent-replay rule as Published (reject new content, allow an exact
        // byte-identical retry) rather than the Unfinished fallthrough below, which would otherwise
        // let it be rebuilt as though no version existed there at all.
        if (pv != null && ("Published".equals(pv.getStatus()) || "Unlisted".equals(pv.getStatus()))) {
            // AWS's idempotency rule ("Overwriting package assets" in CodeArtifact's packages
            // overview) is not scoped to Unfinished versions, and the terminal publish call (the
            // one that finishes a version, or a single-shot generic publish that's Published
            // immediately) is the likeliest one a client retries after a dropped response. A brand
            // new asset name is still rejected outright: once Published, only a byte-identical
            // replay of an asset that's already there is idempotent, nothing new can be added.
            PackageAsset existingAsset = pv.getAssets().get(assetName);
            if (existingAsset == null) {
                throw conflict("Package version '" + version + "' of package '" + packageName + "' is already "
                        + pv.getStatus() + "; no additional assets can be uploaded to it.", version,
                        "package-version");
            }
            // Throws on a genuine mismatch; neither Published nor Unlisted can transition to
            // anything else via republish, so the match/no-stored-hash distinction
            // contentMatchesExisting returns doesn't matter here the way it does for the
            // Unfinished path below.
            contentMatchesExisting(existingAsset, assetName, version, packageName, actualSha256);
            // Only rewrites when the actual disk bytes don't check out: an intact retry (the
            // overwhelmingly common case) must stay a true no-op that needs no write capacity at
            // all, not fail just because the asset store happens to be low on free space. Repairs
            // (missing file, or bytes corrupted independently of Floci) still self-heal here, since
            // existingFileMatches actually reads the file back rather than trusting it's fine.
            if (!existingFileMatches(owner, key, assetName, actualSha256)) {
                writeAssetContent(owner, key, assetName, upload.content());
            }
            return new PublishPackageVersionResult(pv, existingAsset);
        }
        if (pv == null) {
            pv = new CodeArtifactPackageVersion();
            pv.setDomainName(domain);
            pv.setDomainOwner(owner);
            pv.setRegion(region);
            pv.setRepositoryName(repository);
            pv.setFormat(format);
            pv.setNamespace(namespace);
            pv.setPackageName(packageName);
            pv.setVersion(version);
        }

        Map<String, PackageAsset> assets = new LinkedHashMap<>(pv.getAssets());
        PackageAsset existingAsset = assets.get(assetName);
        if (existingAsset != null) {
            // Throws on a genuine mismatch. A confirmed exact match is a true no-op only when this
            // call also isn't trying to finalize the version (unfinished=false): that's a real
            // status transition to Published even when the one asset it happens to touch is
            // unchanged, and must not be skipped just because that asset's bytes already matched.
            boolean matches = contentMatchesExisting(existingAsset, assetName, version, packageName, actualSha256);
            if (matches && unfinished) {
                // Only rewrites when the actual disk bytes don't check out: see the identical
                // reasoning on the Published branch above.
                if (!existingFileMatches(owner, key, assetName, actualSha256)) {
                    writeAssetContent(owner, key, assetName, upload.content());
                }
                return new PublishPackageVersionResult(pv, existingAsset);
            }
        }
        if (existingAsset == null && assets.size() >= MAX_ASSETS_PER_PACKAGE_VERSION) {
            throw new AwsException("ServiceQuotaExceededException",
                    "A package version can have a maximum of " + MAX_ASSETS_PER_PACKAGE_VERSION + " assets.", 402,
                    resourceFields(version, "package-version"));
        }

        PackageAsset asset = new PackageAsset();
        asset.setName(assetName);
        asset.setSize(upload.size());
        asset.setHashes(new LinkedHashMap<>(upload.hashes()));
        writeAssetContent(owner, key, assetName, upload.content());
        assets.put(assetName, asset);
        pv.setAssets(assets);

        pv.setStatus(unfinished ? "Unfinished" : "Published");
        if (!unfinished && pv.getPublishedTime() == null) {
            pv.setPublishedTime(Instant.now().getEpochSecond());
        }
        pv.setRevision(newRevision());

        packageVersions.putForAccount(owner, key, pv);
        return new PublishPackageVersionResult(pv, asset);
    }

    public CodeArtifactPackageVersion describePackageVersion(String region, String domain, String domainOwner,
            String repository, String format, String namespace, String packageName, String version) {
        if (format == null || !PACKAGE_FORMATS.contains(format)) {
            throw validation("format must be one of " + PACKAGE_FORMATS + ".");
        }
        requireNonBlank(domain, "domain");
        requireNonBlank(repository, "repository");
        requireNonBlank(packageName, "package");
        requireNonBlank(version, "packageVersion");
        validatePackageToken("package", packageName);
        validatePackageToken("packageVersion", version);
        if (namespace != null) {
            validatePackageToken("namespace", namespace);
        }
        String owner = effectiveOwner(domainOwner);
        // Maven, npm, and pypi are metadata-free passthroughs straight to their own sidecar, the
        // same reason getPackageVersionAsset bridges to them (see
        // getContainerBackedPackageVersionAsset): publish for these formats never goes through
        // publishPackageVersion, so packageVersions can never hold a record for them.
        if (CONTAINER_BACKED_FORMATS.contains(format)) {
            return describeContainerBackedPackageVersion(region, domain, owner, repository, format, namespace,
                    packageName, version);
        }
        String key = packageVersionKey(region, domain, repository, format, namespace, packageName, version);
        return packageVersions.getForAccount(owner, key)
                .orElseThrow(() -> notFound("Package version '" + version + "' of package '" + packageName
                        + "' was not found.", version, "package-version"));
    }

    /**
     * Lists every asset of one package version. For {@code generic}, reads straight from the
     * version's own stored {@link PackageAsset} map, the same source {@link
     * #getPackageVersionAsset} and {@link #copyGenericPackageVersionAssets} already trust.
     * Container-backed formats have no such record (same reason {@link #describePackageVersion}
     * bridges them), so this reuses {@link RepositorySidecarManager#listPackageVersionAssetNames}
     * ({@code CopyPackageVersions}' own enumeration primitive) and fetches each one to compute its
     * size and hash, the same way {@link #getContainerBackedPackageVersionAsset} already computes
     * a single asset's hash on the fly rather than trusting a stored value that doesn't exist.
     *
     * <p>{@code npm}/{@code nuget} genuinely have exactly one asset per version. {@code pypi} does
     * not: a single release can hold both a source distribution and a wheel, and {@link
     * PypiserverSidecarClient#listPackageVersionAssetNames} already lists every filename
     * pypiserver's own per-project JSON reports for that version, not just one.
     *
     * <p>For a container-backed format, only the names are enumerated up front; {@code
     * maxResults}/{@code nextToken} are applied to that name list before any byte is fetched, so
     * a page request only ever downloads and hashes the assets it actually returns, not every
     * asset the version has.
     */
    public PackageVersionAssetsListResult listPackageVersionAssets(String region, String domain, String domainOwner,
            String repository, String format, String namespace, String packageName, String version,
            Integer maxResults, String nextToken) {
        validatePackageCoordinates(format, namespace, packageName, "listing the assets of");
        requireNonBlank(domain, "domain");
        requireNonBlank(repository, "repository");
        requireNonBlank(version, "packageVersion");
        validatePackageToken("packageVersion", version);
        String owner = effectiveOwner(domainOwner);
        requireRepository(owner, repositoryKey(region, domain, repository), repository);

        PaginatedResult<AssetSummary> page;
        String revision;
        if (CONTAINER_BACKED_FORMATS.contains(format)) {
            RepositorySidecarManager manager = sidecarRegistry.forFormat(format)
                    .orElseThrow(() -> notFound("Package version '" + version + "' of package '" + packageName
                            + "' was not found.", version, "package-version"));
            String repoId = resolveContainerIdAndBeginUse(format, region, domain, owner, repository, manager);
            try {
                if (!manager.packageVersionExists(repoId, domain, repository, namespace, packageName, version)) {
                    throw notFound("Package version '" + version + "' of package '" + packageName
                            + "' was not found.", version, "package-version");
                }
                List<String> assetNames;
                try {
                    assetNames = manager.listPackageVersionAssetNames(repoId, domain, repository, namespace,
                            packageName, version);
                } catch (UnsupportedOperationException e) {
                    throw new AwsException("InternalServerException", "Listing a " + format + " package version's "
                            + "assets is not yet supported by this emulator.", 500);
                }
                PaginatedResult<String> namePage = Pagination.paginate(assetNames, Function.identity(), maxResults,
                        nextToken, 100, 1000, "ValidationException");
                List<AssetSummary> pageAssets = new ArrayList<>();
                for (String assetName : namePage.items()) {
                    RepositorySidecarManager.AssetDigest digest = manager.fetchPackageVersionAssetDigest(repoId,
                                    domain, repository, namespace, packageName, version, assetName)
                            .orElseThrow(() -> new AwsException("InternalServerException", "Could not list version '"
                                    + version + "' of package '" + packageName + "': its asset '" + assetName
                                    + "' disappeared between listing and fetching it.", 500));
                    pageAssets.add(new AssetSummary(assetName, digest.size(), digest.hashes()));
                }
                page = new PaginatedResult<>(pageAssets, namePage.nextToken());
                revision = currentContainerBackedVersionStatus(owner, region, domain, repository, format, namespace,
                        packageName, version, repoId).revision();
            } finally {
                endSidecarUse(manager, repoId);
            }
        } else {
            String key = packageVersionKey(region, domain, repository, format, namespace, packageName, version);
            CodeArtifactPackageVersion pv = packageVersions.getForAccount(owner, key)
                    .orElseThrow(() -> notFound("Package version '" + version + "' of package '" + packageName
                            + "' was not found.", version, "package-version"));
            List<AssetSummary> allAssets = pv.getAssets().values().stream()
                    .map(a -> new AssetSummary(a.getName(), a.getSize(), a.getHashes()))
                    .toList();
            page = Pagination.paginate(allAssets, AssetSummary::name, maxResults, nextToken, 100, 1000,
                    "ValidationException");
            revision = pv.getRevision();
        }
        return new PackageVersionAssetsListResult(format, namespace, packageName, version, revision, page.items(),
                page.nextToken());
    }

    /**
     * Lists the direct dependencies of one package version, extracted from that format's own
     * metadata file (the POM for Maven, {@code package.json} for npm, the wheel/sdist metadata for
     * pypi, the {@code .nuspec} for NuGet). AWS documents this action for exactly those 4 formats
     * ({@link #DEPENDENCY_FORMATS}), narrower than {@link #CONTAINER_BACKED_FORMATS}: generic and
     * Cargo are rejected here even though Cargo's own sparse index already carries a real {@code
     * deps} array, since AWS's own request parameter doc does not list Cargo as a valid format for
     * this specific action.
     */
    public PackageVersionDependenciesListResult listPackageVersionDependencies(String region, String domain,
            String domainOwner, String repository, String format, String namespace, String packageName,
            String version, String nextToken) {
        if (format == null || !DEPENDENCY_FORMATS.contains(format)) {
            throw validation("format must be one of " + DEPENDENCY_FORMATS + ".");
        }
        requireNonBlank(domain, "domain");
        requireNonBlank(repository, "repository");
        requireNonBlank(version, "packageVersion");
        validatePackageToken("packageVersion", version);
        validatePackageCoordinates(format, namespace, packageName, "listing the dependencies of");
        String owner = effectiveOwner(domainOwner);
        requireRepository(owner, repositoryKey(region, domain, repository), repository);

        RepositorySidecarManager manager = sidecarRegistry.forFormat(format)
                .orElseThrow(() -> notFound("Package version '" + version + "' of package '" + packageName
                        + "' was not found.", version, "package-version"));
        String repoId = resolveContainerIdAndBeginUse(format, region, domain, owner, repository, manager);
        try {
            if (!manager.packageVersionExists(repoId, domain, repository, namespace, packageName, version)) {
                throw notFound("Package version '" + version + "' of package '" + packageName
                        + "' was not found.", version, "package-version");
            }
            List<PackageDependency> dependencies;
            try {
                dependencies = manager.listPackageVersionDependencies(repoId, domain, repository, namespace,
                        packageName, version);
            } catch (UnsupportedOperationException e) {
                throw new AwsException("InternalServerException", "Listing a " + format + " package version's "
                        + "dependencies is not yet supported by this emulator.", 500);
            }
            List<IndexedDependency> indexed = new ArrayList<>(dependencies.size());
            for (int i = 0; i < dependencies.size(); i++) {
                indexed.add(new IndexedDependency(i, dependencies.get(i)));
            }
            PaginatedResult<IndexedDependency> page = Pagination.paginate(indexed, this::dependencyCursor, null,
                    nextToken, 100, 1000, "ValidationException");
            String revision = currentContainerBackedVersionStatus(owner, region, domain, repository, format,
                    namespace, packageName, version, repoId).revision();
            return new PackageVersionDependenciesListResult(format, namespace, packageName, version, revision,
                    page.items().stream().map(IndexedDependency::dependency).toList(), page.nextToken());
        } finally {
            endSidecarUse(manager, repoId);
        }
    }

    private record IndexedDependency(int index, PackageDependency dependency) {}

    /**
     * A stable, always-unique pagination cursor for {@link #listPackageVersionDependencies}:
     * every field folded in, plus the entry's own original-list index as a final tiebreaker, so
     * two byte-for-byte identical dependencies (e.g. the same NuGet package id declared under two
     * different target-framework groups with the same version requirement) never share a cursor.
     * Without the index, {@link Pagination#slice}'s own "resume strictly after this cursor" logic
     * would skip every entry sharing the boundary cursor when a page happens to end on one of them.
     */
    private String dependencyCursor(IndexedDependency indexed) {
        PackageDependency dependency = indexed.dependency();
        return (dependency.namespace() == null ? "" : dependency.namespace()) + "\u0000"
                + dependency.packageName() + "\u0000"
                + (dependency.dependencyType() == null ? "" : dependency.dependencyType()) + "\u0000"
                + (dependency.versionRequirement() == null ? "" : dependency.versionRequirement()) + "\u0000"
                + String.format("%010d", indexed.index());
    }

    /**
     * Lists every version of one package. For {@code generic}, reads straight from the stored
     * {@link CodeArtifactPackageVersion} records {@link #genericPackageVersions} already groups by
     * package; container-backed formats have no such record (same reason {@link
     * #describePackageVersion} bridges them), so this reuses each sidecar's own new {@link
     * RepositorySidecarManager#listPackageVersions}.
     *
     * <p>Existence follows the exact same rule {@link #describePackage} already uses (a version
     * published somewhere, or an origin configuration set with {@link
     * #putPackageOriginConfiguration} even with zero versions behind it), rather than
     * {@code genericPackageVersions}/the sidecar's own list being empty on its own: a package
     * origin-config'd but never published to genuinely exists with zero versions, which is an
     * empty {@code versions} list here, not a 404, the same distinction {@code describePackage}
     * already draws.
     *
     * <p>Real AWS returns every status by default ("Package versions of all statuses will be
     * returned by default," the operation's own doc), but two of its own sibling actions'
     * documentation names this exact operation as the one place {@code Archived} and {@code
     * Disposed} versions are hidden unless the caller filters by that exact status
     * (DeletePackageVersions: "Archived packages... don't show up with list package APIs (for
     * example, ListPackageVersions)"; DisposePackageVersions: pass {@code status=Disposed} "to
     * view all disposed package versions"). {@code Unlisted} stays included by default: its own
     * status description only talks about exclusion from each format's own native package-manager
     * listing (a different mechanism, never this management API). Resolved this way rather than
     * guessed, since the two sibling pages directly contradict the general doc's "all statuses"
     * line for exactly these two statuses.
     *
     * <p>{@code sortBy=PUBLISHED_TIME}, the only value {@code PackageVersionSortType} has, is
     * always applied (most recently published first) regardless of whether the caller passes it:
     * there is no other sort mode for an omitted value to mean instead. {@code originType}
     * filters against each version's own real origin ({@link #versionOriginType}): {@code
     * EXTERNAL} for a Maven version this service's own records show was retained from a {@code
     * public:maven-*} external connection, {@code INTERNAL} for every other version, and nothing
     * ever answers {@code UNKNOWN} at all, since every version this service tracks resolves to
     * one of the other two.
     *
     * <p>{@code defaultDisplayVersion} is computed over every {@code Published} version
     * regardless of the {@code status}/{@code originType} filters applied to the returned {@code
     * versions} page, the same way {@code describePackage}'s own fields aren't scoped by anything
     * caller-supplied either: it represents the package's one real default, not a property of
     * this particular request's filters.
     */
    public ListPackageVersionsResult listPackageVersions(String region, String domain, String domainOwner,
            String repository, String format, String namespace, String packageName, String status, String sortBy,
            Integer maxResults, String nextToken, String originType) {
        validatePackageCoordinates(format, namespace, packageName, "listing the versions of");
        requireNonBlank(domain, "domain");
        requireNonBlank(repository, "repository");
        if (status != null && !PACKAGE_VERSION_STATUSES.contains(status)) {
            throw validation("status must be one of " + PACKAGE_VERSION_STATUSES + ".");
        }
        if (sortBy != null && !"PUBLISHED_TIME".equals(sortBy)) {
            throw validation("sortBy must be PUBLISHED_TIME.");
        }
        if (originType != null && !ORIGIN_TYPES.contains(originType)) {
            throw validation("originType must be one of " + ORIGIN_TYPES + ".");
        }
        String owner = effectiveOwner(domainOwner);
        requireRepository(owner, repositoryKey(region, domain, repository), repository);

        String originKey = packageKey(region, domain, repository, format, namespace,
                accountingPackageName(format, packageName));
        boolean hasOriginConfig = packageOriginConfig(owner, originKey, format).isPresent();
        List<PackageVersionEntry> entries;
        String preferredDisplayVersion = null;
        if (CONTAINER_BACKED_FORMATS.contains(format)) {
            RepositorySidecarManager manager = sidecarRegistry.forFormat(format)
                    .orElseThrow(() -> notFound("Package '" + packageName + "' was not found.", packageName,
                            "package"));
            // Resolves repoId and registers use of it atomically (see
            // resolveContainerIdAndBeginUse's own javadoc): a repository delete racing in between
            // those two steps must not be able to run a sidecar's own cleanup to completion before
            // this call gets a chance to register itself as using repoId.
            String repoId = resolveContainerIdAndBeginUse(format, region, domain, owner, repository, manager);
            List<RepositorySidecarManager.PackageVersionTimestamp> raw;
            Map<String, PackageVersionStatusOverride> overridesByVersion;
            try {
                try {
                    raw = manager.listPackageVersions(repoId, domain, repository, namespace, packageName);
                } catch (UnsupportedOperationException e) {
                    throw new AwsException("InternalServerException", "Listing " + format + " package versions is not "
                            + "yet supported by this emulator.", 500);
                }
                // Disposed deletes a version's real sidecar content, so the sidecar's own listing
                // stops naming it. Overrides are the remaining record that it existed.
                overridesByVersion = containerBackedOverridesForPackage(owner, region, domain, repository, format,
                        namespace, packageName);
                if (raw.isEmpty() && overridesByVersion.isEmpty() && !hasOriginConfig) {
                    throw notFound("Package '" + packageName + "' was not found.", packageName, "package");
                }
                preferredDisplayVersion = manager.preferredDisplayVersion(repoId, domain, repository, namespace,
                        packageName).orElse(null);
            } finally {
                endSidecarUse(manager, repoId);
            }
            Set<String> coveredVersions = raw.stream().map(RepositorySidecarManager.PackageVersionTimestamp::version)
                    .collect(Collectors.toSet());
            Stream<PackageVersionEntry> fromSidecar = raw.stream().map(v -> {
                PackageVersionStatusOverride override = overridesByVersion.get(v.version());
                VersionOrigin origin = versionOrigin(region, domain, owner, repository, format, namespace,
                        packageName, v.version());
                if (override != null) {
                    return new PackageVersionEntry(v.version(), override.revision(), override.status(),
                            override.publishedEpochSeconds(), origin.originType(), origin.externalConnectionName(),
                            origin.upstreamRepositoryName());
                }
                return new PackageVersionEntry(v.version(),
                        synthesizeContainerBackedRevision(format, repoId, namespace, packageName, v.version()),
                        "Published", v.publishedTime() == null ? null : v.publishedTime().getEpochSecond(),
                        origin.originType(), origin.externalConnectionName(), origin.upstreamRepositoryName());
            });
            Stream<PackageVersionEntry> disposedOnly = overridesByVersion.entrySet().stream()
                    .filter(e -> !coveredVersions.contains(e.getKey()))
                    .map(e -> {
                        VersionOrigin origin = versionOrigin(region, domain, owner, repository, format, namespace,
                                packageName, e.getKey());
                        return new PackageVersionEntry(e.getKey(), e.getValue().revision(), e.getValue().status(),
                                e.getValue().publishedEpochSeconds(), origin.originType(),
                                origin.externalConnectionName(), origin.upstreamRepositoryName());
                    });
            entries = Stream.concat(fromSidecar, disposedOnly).toList();
        } else {
            List<CodeArtifactPackageVersion> versions = genericPackageVersions(region, domain, owner, repository,
                    format, namespace, packageName);
            if (versions.isEmpty() && !hasOriginConfig) {
                throw notFound("Package '" + packageName + "' was not found.", packageName, "package");
            }
            entries = versions.stream()
                    .map(pv -> {
                        VersionOrigin origin = versionOrigin(region, domain, owner, repository, format, namespace,
                                packageName, pv.getVersion());
                        return new PackageVersionEntry(pv.getVersion(), pv.getRevision(), pv.getStatus(),
                                pv.getPublishedTime(), origin.originType(), origin.externalConnectionName(),
                                origin.upstreamRepositoryName());
                    })
                    .toList();
        }

        String preferredVersion = preferredDisplayVersion;
        // Raised by Greptile's review: npm's own Verdaccio sidecar always points its own
        // dist-tags.latest at whichever version a package's very first-ever stored version
        // happens to be, confirmed live, with no way for a caller's write to suppress that
        // default. A version retained through a claim (an external connection, or, since
        // 16f-UPSTREAM-REPO, a same-domain upstream repository, never a deliberate local publish)
        // is excluded from being read as this preference for exactly that reason: downloading an
        // old, specifically-pinned version must never change what an unpinned npm install resolves
        // to, the same most-recently-published fallback this already uses when
        // preferredDisplayVersion itself is unset. Checked via externalConnectionName/
        // upstreamRepositoryName rather than originType, since a retained version's originType is
        // "INTERNAL" for an upstream-repository claim, not "EXTERNAL" (matching AWS's real
        // PackageVersionOrigin.originType enum), so originType alone can't tell a retained version
        // apart from a direct publish here.
        boolean preferredVersionIsRetained = preferredVersion != null
                && entries.stream().anyMatch(e -> e.version().equals(preferredVersion)
                        && (e.externalConnectionName() != null || e.upstreamRepositoryName() != null));
        String defaultDisplayVersion = preferredVersion != null && !preferredVersionIsRetained
                && entries.stream().anyMatch(e -> e.version().equals(preferredVersion)
                        && "Published".equals(e.status()))
                ? preferredVersion
                : mostRecentlyPublishedVersion(entries);

        List<PackageVersionEntry> matchingOrigin = originType != null
                ? entries.stream().filter(e -> originType.equals(e.originType())).toList()
                : entries;
        List<PackageVersionEntry> filtered = status != null
                ? matchingOrigin.stream().filter(e -> status.equals(e.status())).toList()
                : matchingOrigin.stream()
                        .filter(e -> !"Archived".equals(e.status()) && !"Disposed".equals(e.status()))
                        .toList();

        PaginatedResult<PackageVersionEntry> page = Pagination.paginate(filtered,
                CodeArtifactService::packageVersionSortCursor, maxResults, nextToken, 50, 1000,
                "ValidationException");
        List<PackageVersionSummary> summaries = page.items().stream()
                .map(e -> new PackageVersionSummary(e.version(), e.revision(), e.status(), e.originType(),
                        e.externalConnectionName(), e.upstreamRepositoryName()))
                .toList();
        return new ListPackageVersionsResult(format, namespace, packageName, defaultDisplayVersion, summaries,
                page.nextToken());
    }

    /**
     * {@link Pagination#paginate} always sorts ascending by this cursor, but {@code
     * ListPackageVersions} is always most-recently-published-first (see {@link
     * #listPackageVersions}'s own javadoc): the publish time is inverted into a fixed-width,
     * zero-padded decimal so its own ascending string order is the descending time order this
     * needs, with the version itself as a deterministic tie-break for two versions published in
     * the same second (or, for a {@code generic} {@code Unfinished} version, two with no publish
     * time at all). Fine as an opaque cursor: nothing ever decodes this value back into its parts,
     * the same way every other paginated action here only ever compares whole tokens.
     */
    private static String packageVersionSortCursor(PackageVersionEntry entry) {
        long effectiveSeconds = entry.publishedEpochSeconds() == null ? 0 : entry.publishedEpochSeconds();
        return String.format("%020d:%s", Long.MAX_VALUE - effectiveSeconds, entry.version());
    }

    /**
     * AWS documents Maven and PyPI's {@code defaultDisplayVersion} as simply "the most recently
     * published package version," and this codebase's own research found no stated rule at all
     * for {@code generic} or {@code nuget}: applying the same fallback to those two is the
     * best-justified inference available, not an AWS-confirmed rule for them specifically. Only
     * {@code Published} versions are eligible: an {@code Unfinished} one was never actually
     * completed, so it can never be "the" default to show. {@code null} when nothing qualifies
     * (every version is {@code Unfinished}).
     *
     * <p>Picks the first {@code Published} entry under {@link #packageVersionSortCursor}'s own
     * ordering, rather than independently re-deriving "most recent" from the raw timestamp: a
     * second tie-break computed here that disagreed with the cursor's could list one version
     * first while naming a different one the default. Reusing the cursor also means a sidecar
     * that could not supply a timestamp for any version (so every {@code publishedEpochSeconds}
     * is {@code null}) still gets a deterministic default, whichever {@code Published} version
     * the cursor's own tie-break puts first, instead of reporting none at all.
     */
    private static String mostRecentlyPublishedVersion(List<PackageVersionEntry> entries) {
        return entries.stream()
                .filter(e -> "Published".equals(e.status()))
                .min(Comparator.comparing(CodeArtifactService::packageVersionSortCursor))
                .map(PackageVersionEntry::version)
                .orElse(null);
    }

    public record PackageVersionStatusChangeResult(Map<String, SuccessfulPackageVersionInfo> successfulVersions,
            Map<String, PackageVersionError> failedVersions) {}

    /**
     * Updates one or more versions of a package to {@code Published}, {@code Unlisted}, or {@code
     * Archived} (confirmed against the API reference's own restriction on {@code targetStatus}:
     * {@code Unfinished} is deliberately excluded, matching the User Guide's own note that "once
     * published, a package version cannot be moved back to the Unfinished state"). To reach {@code
     * Disposed}, use {@link #disposePackageVersions} instead; this and that one share every other
     * rule through {@link #applyPackageVersionStatusChange}, confirmed against the User Guide's own
     * worked examples ("Update package version status", "Disposing of package versions") rather
     * than assumed from the shared {@code PackageVersionError} error-code enum alone, since that
     * enum is reused across several batch package-version actions and not every code it lists
     * applies to these two ({@code ALREADY_EXISTS} is {@code CopyPackageVersions}' own "destination
     * already has this version" outcome, which neither of these actions has an equivalent of):
     * <ul>
     * <li>A requested version that does not exist fails {@code NOT_FOUND}.
     * <li>{@code versionRevisions}, if given, fails a version whose current revision does not
     * match with {@code MISMATCHED_REVISION}.
     * <li>{@code expectedStatus}, if given, fails a version whose current status does not match
     * with {@code MISMATCHED_STATUS}.
     * <li>A version whose current status is already {@code Disposed} fails {@code NOT_ALLOWED}:
     * the User Guide is explicit that "you cannot move a package version from Disposed to
     * Archived, Unlisted, or Published, ... the only action that can be taken on a package version
     * that has been disposed is for it to be deleted."
     * <li>The whole call is all-or-nothing, documented as the current (but not contractually
     * guaranteed) behavior: "if one or more versions cannot have their status changed, all other
     * versions will be skipped. ... either all versions are updated successfully or no versions
     * are updated." Every version that would otherwise have succeeded is reported {@code SKIPPED}
     * rather than partially applied.
     * </ul>
     *
     * <p>{@code synchronized} for the same reason every other package-mutating method here is: a
     * concurrent publish, dispose, or another status update racing the same version must never
     * interleave with this method's own read-then-write.
     */
    public synchronized PackageVersionStatusChangeResult updatePackageVersionsStatus(String region, String domain,
            String domainOwner, String repository, String format, String namespace, String packageName,
            List<String> versions, Map<String, String> versionRevisions, String expectedStatus,
            String targetStatus) {
        if (targetStatus == null || !UPDATE_TARGET_STATUSES.contains(targetStatus)) {
            throw validation("targetStatus must be one of " + UPDATE_TARGET_STATUSES + ".");
        }
        if (expectedStatus != null && !UPDATE_EXPECTED_STATUSES.contains(expectedStatus)) {
            throw validation("expectedStatus must be one of " + UPDATE_EXPECTED_STATUSES + ".");
        }
        return applyPackageVersionStatusChange(region, domain, domainOwner, repository, format, namespace,
                packageName, "updating the status of", versions, versionRevisions, expectedStatus, targetStatus,
                false);
    }

    /**
     * Deletes the real assets of one or more versions of a package and sets their status to
     * {@code Disposed}, sharing every other rule with {@link #updatePackageVersionsStatus} through
     * {@link #applyPackageVersionStatusChange} (see that method's own javadoc for the full list).
     * {@code Disposed} has its own, wider valid set for {@code expectedStatus} than {@code
     * UpdatePackageVersionsStatus} allows (confirmed against the API reference: {@code Archived |
     * Disposed | Published | Unfinished | Unlisted}, where {@code UpdatePackageVersionsStatusRequest}
     * has no {@code Disposed} at all), unlike that action, which can never encounter a version
     * already at its own target status, disposing one that is already {@code Disposed} is a
     * meaningful (if pointless) case for a caller to probe for with {@code expectedStatus=Disposed}
     * before trying again with a different one, even though the attempt itself still fails {@code
     * NOT_ALLOWED} (disposing something already disposed changes nothing a second deletion could
     * ever improve on).
     *
     * <p>{@code synchronized} for the same reason {@link #updatePackageVersionsStatus} is.
     */
    public synchronized PackageVersionStatusChangeResult disposePackageVersions(String region, String domain,
            String domainOwner, String repository, String format, String namespace, String packageName,
            List<String> versions, Map<String, String> versionRevisions, String expectedStatus) {
        if (expectedStatus != null && !DISPOSE_EXPECTED_STATUSES.contains(expectedStatus)) {
            throw validation("expectedStatus must be one of " + DISPOSE_EXPECTED_STATUSES + ".");
        }
        return applyPackageVersionStatusChange(region, domain, domainOwner, repository, format, namespace,
                packageName, "disposing", versions, versionRevisions, expectedStatus, "Disposed", true);
    }

    /**
     * Permanently removes one or more versions of a package, every real asset included. Confirmed
     * against the wire model and the User Guide rather than assumed from the shared {@code
     * PackageVersionError} enum alone, the same discipline {@link #disposePackageVersions}'s own
     * javadoc used:
     * <ul>
     * <li>{@code DeletePackageVersionsRequest} has no {@code versionRevisions} field at all
     * (confirmed directly against {@code service-2.json}'s member list), only a single {@code
     * expectedStatus} applied to the whole batch. Unlike {@link #updatePackageVersionsStatus}/
     * {@link #disposePackageVersions}, this can never fail {@code MISMATCHED_REVISION}.
     * <li>{@code expectedStatus} reuses the full, unrestricted {@code PackageVersionStatus} shape
     * (confirmed against the wire model: unlike {@code targetStatus}, it is not narrowed to its
     * own request-specific enum the way {@link #UPDATE_EXPECTED_STATUSES}/{@link
     * #DISPOSE_EXPECTED_STATUSES} are), so every one of the six real status values is accepted.
     * <li>Deleting is explicitly documented as allowed from every status, {@code Disposed}
     * included: "the only action that can be taken on a package version that has been disposed is
     * for it to be deleted." This never reuses {@link #checkStatusTransitionAllowed}, whose
     * Disposed-blocks-further-change rule is specific to {@link #updatePackageVersionsStatus}/
     * {@link #disposePackageVersions} and would otherwise wrongly reject exactly the one case AWS
     * says this action must accept.
     * <li>Unlike {@link #disposePackageVersions}, which keeps a tombstone record so {@link
     * #describePackageVersion} can keep answering {@code Disposed}, a deleted version is
     * documented as "no longer in the repository" at all, the same as one that was never
     * published. {@link #describePackageVersion}/{@link #getPackageVersionAsset} must 404 on it
     * afterward, and the freed coordinate can be freely republished (unlike Archived/Disposed,
     * which {@link #publishPackageVersion}'s own check blocks).
     * <li>The whole call is still all-or-nothing, the same documented behavior {@link
     * #disposePackageVersions} shares: every version that would otherwise have succeeded is
     * reported {@code SKIPPED} rather than partially applied.
     * </ul>
     *
     * <p>{@code synchronized} for the same reason every other package-mutating method here is.
     */
    public synchronized PackageVersionStatusChangeResult deletePackageVersions(String region, String domain,
            String domainOwner, String repository, String format, String namespace, String packageName,
            List<String> versions, String expectedStatus) {
        validatePackageCoordinates(format, namespace, packageName, "deleting versions of");
        requireNonBlank(domain, "domain");
        requireNonBlank(repository, "repository");
        if (expectedStatus != null && !PACKAGE_VERSION_STATUSES.contains(expectedStatus)) {
            throw validation("expectedStatus must be one of " + PACKAGE_VERSION_STATUSES + ".");
        }
        if (versions == null || versions.isEmpty()) {
            throw validation("versions is required and must specify at least one version.");
        }
        if (versions.size() > MAX_PACKAGE_VERSIONS_PER_BATCH_CALL) {
            throw validation("A single call can process at most " + MAX_PACKAGE_VERSIONS_PER_BATCH_CALL
                    + " versions.");
        }
        List<String> requestedVersions = List.copyOf(new LinkedHashSet<>(versions));
        for (String version : requestedVersions) {
            validatePackageToken("packageVersion", version);
        }
        String owner = effectiveOwner(domainOwner);
        requireRepository(owner, repositoryKey(region, domain, repository), repository);

        if (CONTAINER_BACKED_FORMATS.contains(format)) {
            return deleteContainerBackedPackageVersions(region, domain, owner, repository, format, namespace,
                    packageName, requestedVersions, expectedStatus);
        }
        return deleteGenericPackageVersions(region, domain, owner, repository, format, namespace, packageName,
                requestedVersions, expectedStatus);
    }

    /**
     * The one check shared by every requested version in {@link #deletePackageVersions}, for
     * either storage branch: {@code null} means the version is eligible to actually be deleted; a
     * non-null result is the exact failure to report. Deliberately does not reuse {@link
     * #checkStatusTransitionAllowed}: that method's Disposed-blocks-further-change rule does not
     * apply here (see {@link #deletePackageVersions}'s own javadoc), and there is no revision to
     * check against at all, since the real request shape has no {@code versionRevisions} field.
     */
    private static PackageVersionError checkDeletionAllowed(String currentStatus, String expectedStatus) {
        if (expectedStatus != null && !expectedStatus.equals(currentStatus)) {
            return new PackageVersionError("MISMATCHED_STATUS", "current status: " + currentStatus
                    + ", expected status: " + expectedStatus);
        }
        return null;
    }

    /**
     * The {@code generic} branch of {@link #deletePackageVersions}: removes the version's record
     * from {@code packageVersions} first, exactly the way {@link #deletePackage} already does for
     * a whole package's worth of versions, and for the same reason: once the record is gone, no
     * caller can reach its bytes through it regardless of whether the best-effort cleanup below
     * succeeds, so a cleanup failure (logged, not thrown) can never leave a surviving record
     * pointing at bytes that are already gone. This differs from {@link #disposePackageVersions}'s
     * own stricter ordering deliberately: that action keeps a tombstone a failed cleanup could
     * misrepresent, this one does not.
     */
    private PackageVersionStatusChangeResult deleteGenericPackageVersions(String region, String domain, String owner,
            String repository, String format, String namespace, String packageName, List<String> requestedVersions,
            String expectedStatus) {
        Map<String, PackageVersionError> failures = new LinkedHashMap<>();
        List<String> pending = new ArrayList<>();
        Map<String, CodeArtifactPackageVersion> byVersion = new LinkedHashMap<>();
        for (String version : requestedVersions) {
            String key = packageVersionKey(region, domain, repository, format, namespace, packageName, version);
            CodeArtifactPackageVersion pv = packageVersions.getForAccount(owner, key).orElse(null);
            if (pv == null) {
                failures.put(version, new PackageVersionError("NOT_FOUND", "Could not find version " + version));
                continue;
            }
            PackageVersionError failure = checkDeletionAllowed(pv.getStatus(), expectedStatus);
            if (failure != null) {
                failures.put(version, failure);
                continue;
            }
            byVersion.put(version, pv);
            pending.add(version);
        }
        if (!failures.isEmpty()) {
            for (String version : pending) {
                failures.put(version, new PackageVersionError("SKIPPED", "Version " + version + " is skipped"));
            }
            return new PackageVersionStatusChangeResult(Map.of(), failures);
        }

        Map<String, SuccessfulPackageVersionInfo> successes = new LinkedHashMap<>();
        for (String version : pending) {
            CodeArtifactPackageVersion pv = byVersion.get(version);
            String key = packageVersionKey(region, domain, repository, format, namespace, packageName, version);
            packageVersions.deleteForAccount(owner, key);
            for (PackageAsset asset : pv.getAssets().values()) {
                try {
                    deleteAssetContent(owner, key, asset.getName());
                } catch (UncheckedIOException e) {
                    LOG.warnv(e, "Could not delete CodeArtifact asset file for {0}/{1}: {2}", key,
                            asset.getName(), e.getMessage());
                }
            }
            // A generic version deleted and republished under the same coordinates must not
            // inherit its previous CopyPackageVersions(includeFromUpstream) claim, the same
            // container-backed cleanup already does just above for its own deleted versions.
            retainedVersionOriginConnections.remove(ownerScopedKey(owner, key));
            successes.put(version, new SuccessfulPackageVersionInfo(pv.getRevision(), "Deleted"));
        }
        return new PackageVersionStatusChangeResult(successes, Map.of());
    }

    /**
     * The container-backed branch of {@link #deletePackageVersions}: deletes every one of the
     * version's real assets first, through the exact same {@link #deleteContainerBackedVersionAssets}
     * {@link #disposePackageVersions} already uses (real deletion, byte accounting, and Maven
     * metadata cleanup are identical regardless of which action triggered them), propagating any
     * sidecar failure rather than swallowing it, the same ordering {@link #deletePackage}'s own
     * container-backed branch already uses for a whole package. The status override is only
     * cleared afterward, with {@link #clearContainerBackedStatusOverride} rather than {@link
     * #writeContainerBackedStatusOverride}: unlike {@link #disposePackageVersions}, this leaves no
     * tombstone, so {@link #containerBackedVersionExists} reports the version gone entirely once
     * both steps finish, matching the User Guide's "no longer in the repository" wording.
     */
    private PackageVersionStatusChangeResult deleteContainerBackedPackageVersions(String region, String domain,
            String owner, String repository, String format, String namespace, String packageName,
            List<String> requestedVersions, String expectedStatus) {
        String repoId = ensureFormatContainerId(format, region, domain, owner, repository);
        RepositorySidecarManager manager = sidecarRegistry.forFormat(format)
                .orElseThrow(() -> notFound("Package '" + packageName + "' was not found.", packageName, "package"));
        List<RepositorySidecarManager.PackageVersionTimestamp> raw;
        try {
            raw = manager.listPackageVersions(repoId, domain, repository, namespace, packageName);
        } catch (UnsupportedOperationException e) {
            throw new AwsException("InternalServerException", "Deleting " + format + " package versions is not "
                    + "yet supported by this emulator.", 500);
        }
        // Keyed by normalized version (see normalizedContainerBackedVersion), the same as
        // applyContainerBackedStatusChange's own realPublishedTimes. Raised by Greptile's review:
        // BaGetter's own listing can spell a NuGet version differently than a caller's own
        // request does, and the override side index already normalizes on write, so comparing
        // both against the same normalized form here is what keeps existence checks, override
        // reads, and the deletion gate below consistent with every other container-backed lookup.
        Map<String, Instant> realPublishedTimes = new LinkedHashMap<>();
        for (RepositorySidecarManager.PackageVersionTimestamp v : raw) {
            realPublishedTimes.put(normalizedContainerBackedVersion(format, v.version()), v.publishedTime());
        }
        Map<String, PackageVersionStatusOverride> overridesByVersion = containerBackedOverridesForPackage(owner,
                region, domain, repository, format, namespace, packageName);

        Map<String, PackageVersionError> failures = new LinkedHashMap<>();
        List<String> pending = new ArrayList<>();
        Map<String, String> finalRevisionByVersion = new LinkedHashMap<>();
        for (String version : requestedVersions) {
            String matchVersion = normalizedContainerBackedVersion(format, version);
            boolean existsNow = realPublishedTimes.containsKey(matchVersion)
                    || overridesByVersion.containsKey(matchVersion);
            if (!existsNow) {
                failures.put(version, new PackageVersionError("NOT_FOUND", "Could not find version " + version));
                continue;
            }
            PackageVersionStatusOverride override = overridesByVersion.get(matchVersion);
            String currentStatus = override != null ? override.status() : "Published";
            String currentRevision = override != null ? override.revision()
                    : synthesizeContainerBackedRevision(format, repoId, namespace, packageName, version);
            PackageVersionError failure = checkDeletionAllowed(currentStatus, expectedStatus);
            if (failure != null) {
                failures.put(version, failure);
                continue;
            }
            finalRevisionByVersion.put(version, currentRevision);
            pending.add(version);
        }
        if (!failures.isEmpty()) {
            for (String version : pending) {
                failures.put(version, new PackageVersionError("SKIPPED", "Version " + version + " is skipped"));
            }
            return new PackageVersionStatusChangeResult(Map.of(), failures);
        }

        Map<String, SuccessfulPackageVersionInfo> successes = new LinkedHashMap<>();
        for (String version : pending) {
            String matchVersion = normalizedContainerBackedVersion(format, version);
            PackageVersionStatusOverride override = overridesByVersion.get(matchVersion);
            boolean retryingPendingAssets = override != null && !override.pendingAssetNames().isEmpty();
            boolean sidecarStillListsIt = realPublishedTimes.containsKey(matchVersion);
            if (retryingPendingAssets || sidecarStillListsIt) {
                List<String> assetNames;
                if (retryingPendingAssets) {
                    // A retry of a previously partially-failed dispose, or of this same delete
                    // call (see the write below): reuse exactly what is still known to need
                    // cleanup rather than asking the sidecar again, since npm's own listing can no
                    // longer answer this once a prior attempt's own per-asset delete already
                    // updated the packument (see PackageVersionStatusOverride's own javadoc).
                    // Raised by Greptile's review: this case used to fall through to the sidecar
                    // listing below, which for npm no longer named the version at all once its
                    // packument update had landed, so these assets were silently skipped and the
                    // override cleared anyway, orphaning the tarball on disk.
                    assetNames = override.pendingAssetNames();
                } else {
                    try {
                        assetNames = manager.listPackageVersionAssetNames(repoId, domain, repository, namespace,
                                packageName, version);
                    } catch (UnsupportedOperationException e) {
                        throw new AwsException("InternalServerException", "Deleting a package version of this "
                                + "format is not yet supported by this emulator.", 500);
                    }
                }
                // Written before deleting, exactly like disposePackageVersions's own ordering: a
                // sidecar failing partway through this version's own asset deletions must leave
                // pendingAssetNames naming only what genuinely remains, so a retry (another
                // DeletePackageVersions call on the same coordinate) can still find it afterward.
                Instant publishedTime = realPublishedTimes.get(matchVersion);
                writeContainerBackedStatusOverride(owner, region, domain, repository, format, namespace,
                        packageName, version,
                        new PackageVersionStatusOverride(override != null ? override.status() : "Published",
                                override != null ? override.revision() : finalRevisionByVersion.get(version),
                                override != null ? override.publishedEpochSeconds()
                                        : (publishedTime == null ? null : publishedTime.getEpochSecond()),
                                assetNames));
                // Called even when assetNames ends up empty here (every real asset already
                // deleted by an earlier attempt): raised by Greptile's review, {@code
                // deleteContainerBackedVersionAssets}'s own trailing {@code recordVersionDisposed}
                // call is what retries Maven's metadata.xml/checksum cleanup, and gating this call
                // on a non-empty list, as an earlier version of this fix did, meant a retry whose
                // only remaining failure was that metadata update (sidecarStillListsIt true,
                // nothing left in a fresh asset listing) skipped retrying it and cleared the
                // override anyway.
                deleteContainerBackedVersionAssets(manager, repoId, owner, region, domain, repository, format,
                        namespace, packageName, version, assetNames);
            }
            clearContainerBackedStatusOverride(owner, region, domain, repository, format, namespace, packageName,
                    version);
            // npm/pypi readmes are captured separately at publish time (see
            // recordPublishedPackageVersionReadme's own javadoc) and never answered live from the
            // sidecar the way nuget's readme is, so deleting the version here would otherwise leave
            // getPackageVersionReadme still serving it forever.
            String readmeKey = packageVersionKey(region, domain, repository, format, namespace,
                    accountingPackageName(format, packageName), version);
            packageVersionReadmes.remove(ownerScopedKey(owner, readmeKey));
            // Harmless no-op for a format that has never retained anything: a container-backed
            // version deleted and republished under the same coordinates must not inherit its
            // previous claimed retention origin. matchVersion, not readmeKey's own raw version
            // (found by Greptile's review): retainedVersionOriginConnection's own claim is keyed
            // by normalizedContainerBackedVersion, so deleting a nuget version spelled
            // differently than the one it was imported under (AWS's own worked example, 1.00
            // against 1.0.0) would otherwise remove the asset bytes but leave the claim behind,
            // and a later direct push of the same real version would still read back as EXTERNAL.
            String claimKey = packageVersionKey(region, domain, repository, format, namespace,
                    accountingPackageName(format, packageName), matchVersion);
            retainedVersionOriginConnections.remove(ownerScopedKey(owner, claimKey));
            // Bumps this version's own fence (see currentContainerBackedVersionFence's own
            // javadoc): raised by Greptile's review, without this a publish's readme capture
            // already in flight for this exact version, delayed past this delete, would resurrect
            // the readme just removed above, since nothing short of this would ever invalidate its
            // own snapshot.
            containerBackedVersionDeletionFence.put(ownerScopedKey(owner, readmeKey),
                    containerBackedPackageDeletionCounter.incrementAndGet());
            successes.put(version, new SuccessfulPackageVersionInfo(finalRevisionByVersion.get(version), "Deleted"));
        }
        return new PackageVersionStatusChangeResult(successes, Map.of());
    }

    private PackageVersionStatusChangeResult applyPackageVersionStatusChange(String region, String domain,
            String domainOwner, String repository, String format, String namespace, String packageName,
            String action, List<String> versions, Map<String, String> versionRevisions, String expectedStatus,
            String targetStatus, boolean disposing) {
        validatePackageCoordinates(format, namespace, packageName, action);
        requireNonBlank(domain, "domain");
        requireNonBlank(repository, "repository");
        if (versions == null || versions.isEmpty()) {
            throw validation("versions is required and must specify at least one version.");
        }
        if (versions.size() > MAX_PACKAGE_VERSIONS_PER_BATCH_CALL) {
            throw validation("A single call can process at most " + MAX_PACKAGE_VERSIONS_PER_BATCH_CALL
                    + " versions.");
        }
        List<String> requestedVersions = List.copyOf(new LinkedHashSet<>(versions));
        for (String version : requestedVersions) {
            validatePackageToken("packageVersion", version);
        }
        Map<String, String> revisions = versionRevisions == null ? Map.of() : versionRevisions;
        for (Map.Entry<String, String> entry : revisions.entrySet()) {
            String expectedRevision = entry.getValue();
            if (expectedRevision == null || expectedRevision.length() > MAX_REVISION_LENGTH
                    || !VERSION_REVISION_VALUE.matcher(expectedRevision).matches()) {
                throw validation("versionRevisions['" + entry.getKey() + "'] must be 1-" + MAX_REVISION_LENGTH
                        + " characters with no whitespace.");
            }
        }
        String owner = effectiveOwner(domainOwner);
        requireRepository(owner, repositoryKey(region, domain, repository), repository);

        if (CONTAINER_BACKED_FORMATS.contains(format)) {
            return applyContainerBackedStatusChange(region, domain, owner, repository, format, namespace,
                    packageName, requestedVersions, revisions, expectedStatus, targetStatus, disposing);
        }
        return applyGenericStatusChange(region, domain, owner, repository, format, namespace, packageName,
                requestedVersions, revisions, expectedStatus, targetStatus, disposing);
    }

    /**
     * The one check shared by every requested version in both {@link #updatePackageVersionsStatus}
     * and {@link #disposePackageVersions}, for either storage branch: {@code null} means the
     * version is eligible to actually change; a non-null result is the exact failure to report
     * (and, per the all-or-nothing rule both actions document, the reason every other
     * otherwise-eligible version in the same call gets downgraded to {@code SKIPPED} instead).
     *
     * <p>Raised by Greptile's review: an already-{@code Disposed} version used to fail {@code
     * NOT_ALLOWED} unconditionally, including a retry of {@code DisposePackageVersions} itself.
     * For the container-backed branch (see {@link #applyContainerBackedStatusChange}'s own
     * javadoc), the override is written {@code Disposed} before its real assets are deleted, so a
     * sidecar failing partway through left no way to ever finish that cleanup or repair a stale
     * {@code maven-metadata.xml}: every retry hit this exact same unconditional block first.
     * {@code targetStatus} is {@code "Disposed"} if and only if this check is running inside
     * {@link #disposePackageVersions} (confirmed against {@link #UPDATE_TARGET_STATUSES}, which
     * never includes it), so re-disposing an already-disposed version is let through as the
     * idempotent cleanup retry it actually is; {@link #updatePackageVersionsStatus} keeps the
     * unconditional block exactly as the User Guide describes {@code Disposed} ("the package
     * version can no longer be used") for every other target status.
     */
    private static PackageVersionError checkStatusTransitionAllowed(String currentStatus, String currentRevision,
            String version, Map<String, String> revisions, String expectedStatus, String targetStatus) {
        if ("Disposed".equals(currentStatus) && !"Disposed".equals(targetStatus)) {
            return new PackageVersionError("NOT_ALLOWED", "Package version " + version + " has already been "
                    + "disposed and its status can no longer be changed");
        }
        String expectedRevision = revisions.get(version);
        if (expectedRevision != null && !expectedRevision.equals(currentRevision)) {
            return new PackageVersionError("MISMATCHED_REVISION", "current revision: " + currentRevision
                    + ", expected revision: " + expectedRevision);
        }
        if (expectedStatus != null && !expectedStatus.equals(currentStatus)) {
            return new PackageVersionError("MISMATCHED_STATUS", "current status: " + currentStatus
                    + ", expected status: " + expectedStatus);
        }
        return null;
    }

    /**
     * The {@code generic} branch of {@link #applyPackageVersionStatusChange}: reads and writes
     * {@code packageVersions} directly, the same store {@link #publishPackageVersion} and {@link
     * #copyPackageVersions} already use. For {@link #disposePackageVersions}, every asset's bytes
     * are deleted the same way {@link #deletePackage} already deletes a whole package's worth, and
     * the version's own {@code assets} map is cleared, before its status and revision are updated,
     * matching the User Guide's own description of {@code Disposed} ("the assets of the package
     * version will be permanently deleted") rather than leaving the bytes in place with only the
     * status changed.
     *
     * <p>Raised by Greptile's review: the status/revision write used to run only after every
     * asset's delete succeeded, so a failure partway through left the record reading
     * {@code Published} (or whatever it was before) with its full original asset list, even
     * though some of those assets' real bytes were already gone. {@code Disposed} is now written
     * first, the same ordering {@link #applyContainerBackedStatusChange} already uses and for the
     * identical reason (see that method's own javadoc): downloads are blocked immediately, and
     * each asset is removed from the record's own {@code assets} map right after its own delete
     * succeeds, not batched at the end, so a later failure leaves this record naming only the
     * assets genuinely still there. A retry (see {@link #checkStatusTransitionAllowed}'s own
     * javadoc for why a dispose retry is let through at all) then only has those left to finish.
     */
    private PackageVersionStatusChangeResult applyGenericStatusChange(String region, String domain, String owner,
            String repository, String format, String namespace, String packageName, List<String> requestedVersions,
            Map<String, String> revisions, String expectedStatus, String targetStatus, boolean disposing) {
        Map<String, PackageVersionError> failures = new LinkedHashMap<>();
        List<String> pending = new ArrayList<>();
        Map<String, CodeArtifactPackageVersion> byVersion = new LinkedHashMap<>();
        for (String version : requestedVersions) {
            String key = packageVersionKey(region, domain, repository, format, namespace, packageName, version);
            CodeArtifactPackageVersion pv = packageVersions.getForAccount(owner, key).orElse(null);
            if (pv == null) {
                failures.put(version, new PackageVersionError("NOT_FOUND", "Could not find version " + version));
                continue;
            }
            PackageVersionError failure = checkStatusTransitionAllowed(pv.getStatus(), pv.getRevision(), version,
                    revisions, expectedStatus, targetStatus);
            if (failure != null) {
                failures.put(version, failure);
                continue;
            }
            byVersion.put(version, pv);
            pending.add(version);
        }
        if (!failures.isEmpty()) {
            for (String version : pending) {
                failures.put(version, new PackageVersionError("SKIPPED", "Version " + version + " is skipped"));
            }
            return new PackageVersionStatusChangeResult(Map.of(), failures);
        }

        Map<String, SuccessfulPackageVersionInfo> successes = new LinkedHashMap<>();
        for (String version : pending) {
            CodeArtifactPackageVersion pv = byVersion.get(version);
            String key = packageVersionKey(region, domain, repository, format, namespace, packageName, version);
            if (disposing) {
                // Written before deleting below, not after (see this method's own javadoc for
                // why): a failure partway through the loop below must never leave this record
                // reading as more intact (its old status, every asset still listed) than it now
                // really is.
                pv.setStatus(targetStatus);
                pv.setRevision(newRevision());
                packageVersions.putForAccount(owner, key, pv);
                // Unlike deletePackage's own best-effort cleanup, this record is not removed:
                // disposePackageVersions keeps it around with a Disposed status for
                // DescribePackageVersion to keep answering, so a failed delete here must not be
                // swallowed the way deletePackage's already-unreachable leftover bytes can be:
                // reporting success while clearing the asset map would permanently orphan bytes
                // this version's own record can no longer point back to.
                Map<String, PackageAsset> remaining = new LinkedHashMap<>(pv.getAssets());
                for (PackageAsset asset : pv.getAssets().values()) {
                    deleteAssetContent(owner, key, asset.getName());
                    // Removed one at a time, and re-saved after each, so a later asset's delete
                    // failing leaves this record naming only the assets genuinely still there,
                    // letting a retry pick up exactly where this one stopped.
                    remaining.remove(asset.getName());
                    pv.setAssets(Map.copyOf(remaining));
                    packageVersions.putForAccount(owner, key, pv);
                }
            } else {
                pv.setStatus(targetStatus);
                // Raised by Greptile's review: UPDATE_TARGET_STATUSES allows targeting Published
                // from Unfinished (nothing here or in checkStatusTransitionAllowed blocks it), the
                // real way a version with no publishedTime at all finalizes through this action
                // rather than through publishPackageVersion's own normal path, which already sets
                // it on the same condition. Left unset, the version sorts as though never
                // published (behind every real release in packageVersionSortCursor's own
                // ordering) and may never become defaultDisplayVersion.
                if ("Published".equals(targetStatus) && pv.getPublishedTime() == null) {
                    pv.setPublishedTime(Instant.now().getEpochSecond());
                }
                pv.setRevision(newRevision());
                packageVersions.putForAccount(owner, key, pv);
            }
            successes.put(version, new SuccessfulPackageVersionInfo(pv.getRevision(), pv.getStatus()));
        }
        return new PackageVersionStatusChangeResult(successes, Map.of());
    }

    /**
     * The container-backed branch of {@link #applyPackageVersionStatusChange}: {@link
     * RepositorySidecarManager#listPackageVersions} is fetched exactly once up front (rather than
     * once per requested version) both to check which requested versions are real and to capture
     * each one's publish time, reused by {@link #currentContainerBackedVersionStatus}'s own default
     * once this call writes an override for it. For {@link #disposePackageVersions}, every one of
     * the version's real assets is deleted through {@link RepositorySidecarManager#listPackageVersionAssetNames}/
     * {@link RepositorySidecarManager#deletePackageVersionAsset}, the only primitives this sidecar
     * interface exposes for it; no client needed a new method of its own.
     */
    private PackageVersionStatusChangeResult applyContainerBackedStatusChange(String region, String domain,
            String owner, String repository, String format, String namespace, String packageName,
            List<String> requestedVersions, Map<String, String> revisions, String expectedStatus,
            String targetStatus, boolean disposing) {
        String repoId = ensureFormatContainerId(format, region, domain, owner, repository);
        RepositorySidecarManager manager = sidecarRegistry.forFormat(format)
                .orElseThrow(() -> notFound("Package '" + packageName + "' was not found.", packageName, "package"));
        List<RepositorySidecarManager.PackageVersionTimestamp> raw;
        try {
            raw = manager.listPackageVersions(repoId, domain, repository, namespace, packageName);
        } catch (UnsupportedOperationException e) {
            throw new AwsException("InternalServerException", "Changing " + format + " package version status is "
                    + "not yet supported by this emulator.", 500);
        }
        // Built with a plain loop, not Collectors.toMap: a sidecar that could not supply a
        // timestamp for one of its versions (see listPackageVersions's own handling of this same
        // possibility) reports a null publishedTime, and Map.merge, which toMap uses internally,
        // throws NullPointerException on a null value. Keyed by the normalized version (see
        // normalizedContainerBackedVersion, raised again by Greptile's review): BaGetter's own
        // listing can spell a NuGet version differently than a caller's own request does, and the
        // override side index below already normalizes on write, so comparing both against the
        // same normalized form below is what actually keeps existence/override matching
        // consistent with GetPackageVersionAsset's own normalized lookup.
        Map<String, Instant> realPublishedTimes = new LinkedHashMap<>();
        for (RepositorySidecarManager.PackageVersionTimestamp v : raw) {
            realPublishedTimes.put(normalizedContainerBackedVersion(format, v.version()), v.publishedTime());
        }
        Map<String, PackageVersionStatusOverride> overridesByVersion = containerBackedOverridesForPackage(owner,
                region, domain, repository, format, namespace, packageName);

        Map<String, PackageVersionError> failures = new LinkedHashMap<>();
        List<String> pending = new ArrayList<>();
        Map<String, Long> pendingPublishedEpochSeconds = new LinkedHashMap<>();
        for (String version : requestedVersions) {
            String matchVersion = normalizedContainerBackedVersion(format, version);
            boolean existsNow = realPublishedTimes.containsKey(matchVersion)
                    || overridesByVersion.containsKey(matchVersion);
            if (!existsNow) {
                failures.put(version, new PackageVersionError("NOT_FOUND", "Could not find version " + version));
                continue;
            }
            PackageVersionStatusOverride override = overridesByVersion.get(matchVersion);
            String currentStatus = override != null ? override.status() : "Published";
            String currentRevision = override != null ? override.revision()
                    : synthesizeContainerBackedRevision(format, repoId, namespace, packageName, version);
            PackageVersionError failure = checkStatusTransitionAllowed(currentStatus, currentRevision, version,
                    revisions, expectedStatus, targetStatus);
            if (failure != null) {
                failures.put(version, failure);
                continue;
            }
            Long publishedEpochSeconds;
            if (override != null) {
                publishedEpochSeconds = override.publishedEpochSeconds();
            } else {
                Instant publishedTime = realPublishedTimes.get(matchVersion);
                publishedEpochSeconds = publishedTime == null ? null : publishedTime.getEpochSecond();
            }
            pendingPublishedEpochSeconds.put(version, publishedEpochSeconds);
            pending.add(version);
        }
        if (!failures.isEmpty()) {
            for (String version : pending) {
                failures.put(version, new PackageVersionError("SKIPPED", "Version " + version + " is skipped"));
            }
            return new PackageVersionStatusChangeResult(Map.of(), failures);
        }

        Map<String, SuccessfulPackageVersionInfo> successes = new LinkedHashMap<>();
        for (String version : pending) {
            List<String> assetNames = List.of();
            if (disposing) {
                String matchVersion = normalizedContainerBackedVersion(format, version);
                PackageVersionStatusOverride existing = overridesByVersion.get(matchVersion);
                if (existing != null && "Disposed".equals(existing.status())) {
                    // A retry of a previously partially-failed dispose (see
                    // PackageVersionStatusOverride's own javadoc for why the sidecar's own
                    // listing can no longer answer this for npm specifically): reuse exactly
                    // what is still known to need cleanup rather than asking the sidecar again.
                    assetNames = existing.pendingAssetNames();
                } else {
                    try {
                        assetNames = manager.listPackageVersionAssetNames(repoId, domain, repository, namespace,
                                packageName, version);
                    } catch (UnsupportedOperationException e) {
                        throw new AwsException("InternalServerException", "Disposing a package version of this "
                                + "format is not yet supported by this emulator.", 500);
                    }
                }
            }
            PackageVersionStatusOverride updated = new PackageVersionStatusOverride(targetStatus, newRevision(),
                    pendingPublishedEpochSeconds.get(version), assetNames);
            // Written before deleting below, not after: a sidecar failing partway through this
            // version's own asset deletions (the one real way this loop can throw) would otherwise
            // leave it marked Published with some assets already gone. There is no cheap way to
            // roll a partial sidecar delete back (unlike copyContainerBackedPackageVersions's own
            // write path, which can restore a destination's original bytes because it never
            // deletes more than it is about to replace), so this can't promise every earlier
            // version in the same batch rolls back too, only that this exact version never reads
            // as more intact than it now really is.
            writeContainerBackedStatusOverride(owner, region, domain, repository, format, namespace, packageName,
                    version, updated);
            if (disposing) {
                deleteContainerBackedVersionAssets(manager, repoId, owner, region, domain, repository, format,
                        namespace, packageName, version, assetNames);
                // Bumps this version's own fence (see currentContainerBackedVersionFence's own
                // javadoc): without this, a Maven external-connection import already fetching an
                // asset for this exact version, delayed past this dispose, would write it back
                // into the sidecar after disposal already deleted every real asset, leaving a
                // disposed version with real bytes again.
                String versionFenceKey = ownerScopedKey(owner, packageVersionKey(region, domain, repository, format,
                        namespace, accountingPackageName(format, packageName), version));
                containerBackedVersionDeletionFence.put(versionFenceKey,
                        containerBackedPackageDeletionCounter.incrementAndGet());
            }
            successes.put(version, new SuccessfulPackageVersionInfo(updated.revision(), updated.status()));
        }
        return new PackageVersionStatusChangeResult(successes, Map.of());
    }

    /**
     * {@link #disposePackageVersions}'s real deletion for a container-backed version: every asset
     * name {@link RepositorySidecarManager#listPackageVersionAssetNames} still reports (the version
     * has not been disposed yet at the point this runs, so these are genuinely all still there) is
     * fetched (to measure its real size) and then deleted one at a time through {@link
     * RepositorySidecarManager#deletePackageVersionAsset}, the same primitive {@code
     * DeletePackageVersionAsset} itself already uses for one asset at a time. The bytes freed are
     * subtracted from {@link #containerBackedAssetBytes}'s own package-level total, floored at 0:
     * without this, {@code DescribeDomain}'s {@code assetSizeBytes} would keep counting a disposed
     * version's bytes forever, the same way {@link #recordContainerBackedAssetBytes} already
     * accounts for every container-backed publish adding to that same total. This runs inside
     * {@link #disposePackageVersions}'s own {@code synchronized} call, unlike that method's own
     * fence-checked accounting, so no separate race guard is needed here. {@link
     * RepositorySidecarManager#recordVersionDisposed} runs last, once every asset is confirmed
     * gone, for a sidecar (Maven) whose own native listing can otherwise keep naming a version
     * whose assets no longer exist.
     *
     * <p>Raised by Greptile's review: every asset's size used to be measured immediately before
     * deleting that exact asset, interleaved one at a time. {@code PypiserverSidecarClient}'s own
     * {@code deletePackageVersionAsset} removes every file sharing the same raw package name and
     * version in one call (confirmed live, the same quirk {@link #copyContainerBackedPackageVersions}'s
     * own write path already works around), so deleting a release's first file could silently
     * delete a sibling too; that sibling's own turn in this same loop then measured 0 bytes for
     * content already gone, undercounting what {@link #containerBackedAssetBytes} subtracts below.
     * Every asset is now measured in its own pass, before any of them are deleted, exactly like
     * that same write path's own two-phase ordering.
     *
     * <p>Raised again by Greptile's review, once a dispose retry (see {@link
     * #checkStatusTransitionAllowed}'s own javadoc) became possible: subtracting the whole
     * batch's bytes only after every delete (and the metadata update after that) succeeded meant a
     * failure partway through lost the freed bytes of every asset already genuinely deleted before
     * it, since a retry's own fresh {@link RepositorySidecarManager#listPackageVersionAssetNames}
     * call never lists them again to measure a second time. Each asset's own measured size is now
     * subtracted right after that exact asset's own delete call returns, so a later failure (in a
     * sibling's delete, or in {@link RepositorySidecarManager#recordVersionDisposed} itself) never
     * loses bytes this method already knows for certain are gone.
     *
     * <p>Raised a third time by Greptile's review: {@code assetNames} is now the caller's own
     * (the one real way to still know, for npm specifically, see {@code
     * PackageVersionStatusOverride}'s own javadoc) rather than this method re-listing it fresh,
     * and the override's {@code pendingAssetNames} is updated right after each asset's own
     * delete succeeds, not just {@link #containerBackedAssetBytes}: a later asset's delete
     * failing must leave that field naming only what is genuinely still real, the same per-item
     * bookkeeping {@link #applyGenericStatusChange} already does for its own in-memory
     * {@code assets} map.
     */
    private void deleteContainerBackedVersionAssets(RepositorySidecarManager manager, String repoId, String owner,
            String region, String domain, String repository, String format, String namespace, String packageName,
            String version, List<String> assetNames) {
        Map<String, Long> sizeByAssetName = new LinkedHashMap<>();
        for (String assetName : assetNames) {
            sizeByAssetName.put(assetName, manager.fetchPackageVersionAssetDigest(repoId, domain, repository,
                    namespace, packageName, version, assetName).map(RepositorySidecarManager.AssetDigest::size)
                    .orElse(0L));
        }
        String key = ownerScopedKey(owner, packageKey(region, domain, repository, format, namespace,
                accountingPackageName(format, packageName)));
        List<String> remaining = new ArrayList<>(assetNames);
        for (String assetName : assetNames) {
            manager.deletePackageVersionAsset(repoId, domain, repository, namespace, packageName, version,
                    assetName);
            remaining.remove(assetName);
            recordPendingAssetNames(owner, region, domain, repository, format, namespace, packageName, version,
                    List.copyOf(remaining));
            long freedBytes = sizeByAssetName.get(assetName);
            if (freedBytes > 0) {
                containerBackedAssetBytes.computeIfPresent(key, (k, existing) -> Math.max(0, existing - freedBytes));
            }
        }
        manager.recordVersionDisposed(repoId, namespace, packageName, version);
    }

    /**
     * {@link #deleteContainerBackedVersionAssets}'s own per-asset update of {@code
     * pendingAssetNames} alone, leaving the override's {@code status}/{@code revision}/{@code
     * publishedEpochSeconds} exactly as they already are. A no-op if no override exists for this
     * version at all, which should never happen for either of this method's own callers (both
     * write one, with {@code disposing} true, immediately before calling it).
     */
    private void recordPendingAssetNames(String owner, String region, String domain, String repository,
            String format, String namespace, String packageName, String version, List<String> remaining) {
        String key = packageVersionKey(region, domain, repository, format, namespace,
                accountingPackageName(format, packageName), normalizedContainerBackedVersion(format, version));
        PackageVersionStatusOverride current =
                containerBackedPackageVersionStatusOverrides.get(ownerScopedKey(owner, key));
        if (current == null) {
            return;
        }
        writeContainerBackedStatusOverride(owner, region, domain, repository, format, namespace, packageName,
                version, new PackageVersionStatusOverride(current.status(), current.revision(),
                        current.publishedEpochSeconds(), remaining));
    }

    /**
     * {@code GetPackageVersionAsset} for a version with a status of {@code Archived} or {@code
     * Disposed} must 404 even though, for {@code Archived}, the bytes are still physically
     * present: confirmed against the User Guide's own worked example of an upstream fetch hitting
     * a package version with one of these two statuses in the upstream repository ("the response
     * will be 404 (Not Found) because the assets of package versions in those two statuses are
     * not downloadable"), which states the restriction as a property of the status itself, not
     * something specific to the upstream path the example happens to illustrate it with. {@code
     * Unlisted} is deliberately not checked here: the User Guide draws it out explicitly as the
     * one status that still allows a normal download ("if the Unlisted package version is already
     * referenced in an npm package-lock.json file, it can still be downloaded and installed").
     *
     * <p>The native per-format data planes ({@code CodeArtifactMavenController}'s GAV path,
     * {@code CodeArtifactNpmDataPlane}'s tarball route, {@code CodeArtifactPypiController}'s raw
     * filename-only download route, {@code CodeArtifactNuGetController}'s content route) each
     * call this same check too, via {@link #requireContainerBackedVersionDownloadable}, before
     * proxying a GET straight to their own sidecar: see that method's own javadoc for why only
     * {@code Archived} needs an active block there (a {@code Disposed} version's native download
     * already 404s against the sidecar directly, since its bytes are genuinely gone).
     */
    private static void requireAssetDownloadable(String status, String version) {
        if ("Archived".equals(status) || "Disposed".equals(status)) {
            throw notFound("Package version '" + version + "' was not found.", version, "package-version");
        }
    }

    /**
     * A container-backed version "exists" if either the sidecar itself still has it, or Floci
     * holds a status override for it: once {@code DisposePackageVersions} deletes a version's
     * real sidecar content, {@link RepositorySidecarManager#packageVersionExists} alone would
     * start reporting it gone, even though AWS's own documented behavior is that a disposed
     * version keeps answering {@code DescribePackageVersion} (just with a {@code Disposed}
     * status and no assets) rather than ever reverting to a plain 404 as if it had never existed.
     *
     * <p>The override lookup normalizes through {@link #accountingPackageName} and {@link
     * #normalizedContainerBackedVersion}, the sidecar call does not: this mirrors how {@link
     * #recordPublishedPackageVersionReadme} already keys its own per-version, container-backed-only
     * bookkeeping, so a pypi/nuget package (or NuGet version) addressed under two case-,
     * punctuation-, or numeric-equivalent spellings (which the real sidecar itself treats as the
     * same package/version) still finds the one override either spelling wrote, while the sidecar
     * call itself is left to each client's own normalization against the real container.
     */
    private boolean containerBackedVersionExists(RepositorySidecarManager manager, String owner, String region,
            String domain, String repository, String format, String namespace, String packageName, String version,
            String repoId) {
        String key = packageVersionKey(region, domain, repository, format, namespace,
                accountingPackageName(format, packageName), normalizedContainerBackedVersion(format, version));
        return containerBackedPackageVersionStatusOverrides.containsKey(ownerScopedKey(owner, key))
                || manager.packageVersionExists(repoId, domain, repository, namespace, packageName, version);
    }

    /**
     * A container-backed version's current status and revision: whatever {@link
     * #updatePackageVersionsStatus}/{@link #disposePackageVersions} last recorded for it, or, for
     * a version neither has ever touched, the implicit {@code Published} status every
     * container-backed version starts in (nothing here ever lands one in {@code Unfinished} the
     * way a generic publish deliberately can, since a real {@code mvn deploy}/{@code npm
     * publish}/{@code twine upload} only ever lands a version by completing it in one shot) with
     * its usual coordinate-derived {@link #synthesizeContainerBackedRevision}. Callers that also
     * need to know whether the version exists at all check that separately with {@link
     * #containerBackedVersionExists} first; this always returns a value either way.
     */
    private PackageVersionStatusOverride currentContainerBackedVersionStatus(String owner, String region,
            String domain, String repository, String format, String namespace, String packageName, String version,
            String repoId) {
        String key = packageVersionKey(region, domain, repository, format, namespace,
                accountingPackageName(format, packageName), normalizedContainerBackedVersion(format, version));
        PackageVersionStatusOverride override =
                containerBackedPackageVersionStatusOverrides.get(ownerScopedKey(owner, key));
        if (override != null) {
            return override;
        }
        return new PackageVersionStatusOverride("Published",
                synthesizeContainerBackedRevision(format, repoId, namespace, packageName, version), null, List.of());
    }

    /**
     * Writes one version's status override, keeping {@link #containerBackedPackageVersionStatusOverrides}
     * and its {@link #containerBackedOverriddenVersionsByPackage} side index in sync: every writer
     * goes through this rather than touching either map directly, so the two can never drift apart.
     */
    private void writeContainerBackedStatusOverride(String owner, String region, String domain, String repository,
            String format, String namespace, String packageName, String version,
            PackageVersionStatusOverride override) {
        String accountingName = accountingPackageName(format, packageName);
        String normalizedVersion = normalizedContainerBackedVersion(format, version);
        String versionKey = ownerScopedKey(owner,
                packageVersionKey(region, domain, repository, format, namespace, accountingName,
                        normalizedVersion));
        containerBackedPackageVersionStatusOverrides.put(versionKey, override);
        String packageKey = ownerScopedKey(owner, packageKey(region, domain, repository, format, namespace,
                accountingName));
        containerBackedOverriddenVersionsByPackage.computeIfAbsent(packageKey, k -> ConcurrentHashMap.newKeySet())
                .add(normalizedVersion);
        if (namespace == null) {
            String repoFormatKey = ownerScopedKey(owner, repositoryFormatKey(region, domain, repository, format));
            containerBackedOverriddenPackagesByRepository.computeIfAbsent(repoFormatKey,
                    k -> ConcurrentHashMap.newKeySet()).add(accountingName);
        }
    }

    /**
     * Removes one version's status override, the counterpart to {@link
     * #writeContainerBackedStatusOverride}: {@link #copyContainerBackedPackageVersions} calls this
     * after successfully overwriting a destination version's real content, and {@link
     * #forgetContainerBackedStatusOverride} exposes it to every native publish path, so a status
     * an earlier {@link #updatePackageVersionsStatus}/{@link #disposePackageVersions} call
     * recorded for whatever used to be at that coordinate doesn't keep describing (and, through
     * {@link #requireAssetDownloadable}, blocking downloads of) the content that just replaced it.
     * A version with no override to begin with is a no-op, matching every other removal here.
     */
    private void clearContainerBackedStatusOverride(String owner, String region, String domain, String repository,
            String format, String namespace, String packageName, String version) {
        String accountingName = accountingPackageName(format, packageName);
        String normalizedVersion = normalizedContainerBackedVersion(format, version);
        String versionKey = ownerScopedKey(owner,
                packageVersionKey(region, domain, repository, format, namespace, accountingName,
                        normalizedVersion));
        containerBackedPackageVersionStatusOverrides.remove(versionKey);
        String packageKey = ownerScopedKey(owner, packageKey(region, domain, repository, format, namespace,
                accountingName));
        Set<String> versions = containerBackedOverriddenVersionsByPackage.get(packageKey);
        if (versions != null) {
            versions.remove(normalizedVersion);
        }
    }

    /**
     * Found by Qodo review, as a remaining half of the same finding its own copy-side fix (see
     * {@link #clearContainerBackedStatusOverride}'s javadoc) only partly closed: {@code
     * copyContainerBackedPackageVersions} clears a stale override on its own overwrite path, but
     * nothing cleared one for a <em>native</em> publish, a real {@code mvn deploy}/{@code npm
     * publish}/twine upload/{@code dotnet nuget push} that successfully republishes a coordinate
     * an earlier {@link #updatePackageVersionsStatus}/{@link #disposePackageVersions} call left
     * Archived or Disposed. Each native proxy controller (Maven, npm, pypi, nuget) calls this
     * right alongside its own existing {@link #recordContainerBackedAssetBytes} call, for the
     * exact same "a real write just happened" signal, whenever it has a specific version to name;
     * {@code CodeArtifactMavenController}'s own bare {@code maven-metadata.xml} PUT has none
     * (see its own GAV-parsing javadoc) and skips this entirely, since that path never represents
     * one specific version's content changing.
     */
    public synchronized void forgetContainerBackedStatusOverride(String region, String domain, String domainOwner,
            String repository, String format, String namespace, String packageName, String version) {
        String owner = effectiveOwner(domainOwner);
        clearContainerBackedStatusOverride(owner, region, domain, repository, format, namespace, packageName,
                version);
    }

    /**
     * The native publish paths' counterpart to the publish:BLOCK check {@link
     * #publishPackageVersion} runs for the generic format: {@code mvn deploy}, {@code npm publish},
     * {@code twine upload} and {@code dotnet nuget push} each reach their own controller rather
     * than {@code PublishPackageVersion}, so each controller calls this before its real sidecar
     * write and before its own byte-identical republish shortcut. The restriction is per package,
     * not per version, so it applies whether or not the request names a version at all.
     *
     * <p>Covers a restriction set through {@link #putPackageOriginConfiguration} and the
     * publish:BLOCK default {@link #ensureRetainedPackageOriginDefault} writes for a package first
     * retained from an external connection. Retention itself never passes through here: each
     * external connection importer writes to its sidecar directly.
     */
    public synchronized void requireContainerBackedPackagePublishAllowed(String region, String domain,
            String domainOwner, String repository, String format, String namespace, String packageName) {
        requireDirectPublishAllowed(effectiveOwner(domainOwner), region, domain, repository, format, namespace,
                packageName);
    }

    /**
     * Keyed through {@link #accountingPackageName}, not the raw {@code packageName}, so this sees
     * the same config {@link #putPackageOriginConfiguration} and {@link
     * #isUpstreamRetentionBlocked} key by for a format (nuget, pypi) whose names are
     * case/punctuation normalized.
     *
     * <p>Both the generic {@link #publishPackageVersion} and every native proxy controller (via
     * {@link #requireContainerBackedPackagePublishAllowed}) call this one method before their own
     * real write, so the package-level check below and the package-group check that follows it
     * apply identically regardless of format. Raised by Qodo's review of this PR: the group check
     * originally lived inline in {@code publishPackageVersionLocked} (the generic-only caller),
     * so {@code mvn deploy}/{@code npm publish}/{@code twine upload}/{@code dotnet nuget push}
     * could publish straight past a package group's {@code PUBLISH: BLOCK}, allow-list, or
     * weak-match block. Moving it here, below the package-level check both callers already
     * shared, closes that gap for every format at once instead of duplicating the check in each
     * native controller.
     */
    private void requireDirectPublishAllowed(String owner, String region, String domain, String repository,
            String format, String namespace, String packageName) {
        String originKey = packageKey(region, domain, repository, format, namespace,
                accountingPackageName(format, packageName));
        String publishRestriction = packageOriginConfig(owner, originKey, format)
                .map(PackageOriginConfig::getPublishRestriction)
                .orElse("ALLOW");
        if ("BLOCK".equals(publishRestriction)) {
            throw conflict("Package '" + packageName + "' cannot be published because its origin configuration "
                    + "blocks direct publish.", packageName, "package");
        }
        // The package's own origin configuration isn't BLOCK (just enforced above), which the
        // User Guide describes as "effectively deferring to the associated package group's
        // origin control settings": resolve this package's associated group (if any) and apply
        // "How package origin controls interact with package group origin controls" (BLOCK
        // always wins over ALLOW). A weak match (see PackageGroupPatterns' own javadoc) is
        // blocked outright, regardless of the group's configured mode, as CodeArtifact's defense
        // against a dependency-confusion attack that spells a package to just barely dodge a
        // strong match.
        List<PackageGroup> groupsInDomain = allPackageGroupsInDomain(owner, region, domain);
        Optional<AssociatedGroupMatch> associatedGroup = findAssociatedGroup(groupsInDomain,
                PackageGroupPatterns.packagePath(format, namespace, packageName));
        if (associatedGroup.isPresent()) {
            if (associatedGroup.get().strength() == PackageGroupPatterns.MatchStrength.WEAK) {
                throw conflict("Package '" + packageName + "' cannot be published because it only weakly "
                        + "matches package group '" + associatedGroup.get().group().getPattern() + "', which "
                        + "blocks direct publish for weak matches.", packageName, "package");
            }
            if (!groupAllowsPublish(groupsInDomain, associatedGroup.get().group(), repository)) {
                throw conflict("Package '" + packageName + "' cannot be published because its associated "
                        + "package group '" + associatedGroup.get().group().getPattern() + "' blocks direct "
                        + "publish for this repository.", packageName, "package");
            }
        }
    }

    /**
     * Raised by hectorvent's review of this same PR: {@link #forgetContainerBackedStatusOverride}
     * only ever ran <em>after</em> each native proxy controller's real sidecar write already
     * succeeded, which cleared an Archived/Disposed override once Reposilite/Verdaccio/pypiserver/
     * BaGetter had already accepted (and written) the republished content, exactly the outcome
     * {@link #publishPackageVersion}'s own Archived/Disposed block exists to prevent for the
     * generic format. The User Guide draws no byte-identical exception for either status the way
     * it does for a plain idempotent retry of a {@code Published}/{@code Unlisted} version (see
     * {@link #publishPackageVersion}'s own javadoc), so this is unconditional, independent of
     * whether the incoming content happens to match what is already there.
     *
     * <p>Each native proxy controller calls this first, before issuing its own real write, so a
     * blocked coordinate is refused outright rather than accepted and then silently un-blocked;
     * {@code CodeArtifactMavenController}'s bare {@code maven-metadata.xml} PUT has no specific
     * version to check against (see its own GAV-parsing javadoc) and skips this entirely, the same
     * case {@link #forgetContainerBackedStatusOverride} already skips it for.
     *
     * <p>Returns the override's own revision if one exists at this exact moment, or {@code null}
     * if none does; a caller whose own real write later succeeds passes whichever came back here
     * straight into {@link #forgetContainerBackedStatusOverrideIfUnchanged}, not this class's own
     * unconditional {@link #forgetContainerBackedStatusOverride} (see that method's own javadoc for
     * why the distinction matters).
     */
    public synchronized String requireContainerBackedVersionNotArchivedOrDisposed(String region, String domain,
            String domainOwner, String repository, String format, String namespace, String packageName,
            String version) {
        String owner = effectiveOwner(domainOwner);
        String key = packageVersionKey(region, domain, repository, format, namespace,
                accountingPackageName(format, packageName), normalizedContainerBackedVersion(format, version));
        PackageVersionStatusOverride override =
                containerBackedPackageVersionStatusOverrides.get(ownerScopedKey(owner, key));
        if (override != null && ("Archived".equals(override.status()) || "Disposed".equals(override.status()))) {
            throw conflict("Package version '" + version + "' of package '" + packageName + "' is "
                    + override.status() + " and cannot be republished.", version, "package-version");
        }
        return override == null ? null : override.revision();
    }

    /**
     * The download-side counterpart to {@link #requireContainerBackedVersionNotArchivedOrDisposed}
     * above: blocks a native per-format download route (Maven's GAV path, npm's tarball route,
     * nuget's content route, pypi's filename route) from serving an {@code Archived} version's
     * bytes, the same way {@link #getContainerBackedPackageVersionAsset} already blocks it for
     * {@code GetPackageVersionAsset} itself, via this exact same {@link #requireAssetDownloadable}.
     * {@code Disposed} needs no real check here: {@link #deleteContainerBackedVersionAssets}
     * already deletes the sidecar's own bytes, so a disposed version's native download already
     * 404s against the sidecar directly, with nothing left here to block, but this still covers
     * it anyway, so a caller never has to reason about which of the two statuses this does or
     * doesn't close.
     *
     * <p>Unlike {@link #requireContainerBackedVersionNotArchivedOrDisposed}, this takes an
     * already-resolved {@code owner} and {@code repoId} rather than a raw {@code domainOwner}:
     * every native controller has already resolved both, {@code owner} from its own token scope,
     * {@code repoId} from its own {@link #ensureFormatContainerId} call, before it ever reaches
     * this check, so re-resolving either here would only repeat work the caller already paid for.
     *
     * <p>Not {@code synchronized}, unlike that counterpart: nothing here writes, so there is no
     * race to close, the same reasoning that already leaves {@link
     * #getContainerBackedPackageVersionAsset}'s own call to {@link
     * #currentContainerBackedVersionStatus} unsynchronized.
     */
    public void requireContainerBackedVersionDownloadable(String owner, String region, String domain,
            String repository, String format, String namespace, String packageName, String version,
            String repoId) {
        PackageVersionStatusOverride state = currentContainerBackedVersionStatus(owner, region, domain, repository,
                format, namespace, packageName, version, repoId);
        requireAssetDownloadable(state.status(), version);
    }

    /**
     * Raised by Greptile's review of this same PR: a native publish's own check, real sidecar
     * write, and override clear are three separate calls (necessarily, since the real write sits
     * in between and this class's own lock cannot be held across it), so a concurrent {@link
     * #updatePackageVersionsStatus}/{@link #disposePackageVersions} call that lands strictly
     * between the check and the clear writes a brand new override this publish never saw, only for
     * the unconditional {@link #forgetContainerBackedStatusOverride} to erase it afterward,
     * silently undoing a status change its own caller had already been told succeeded.
     *
     * <p>{@code expectedRevisionOrNull} is whatever {@link
     * #requireContainerBackedVersionNotArchivedOrDisposed} returned when the caller's own guard
     * check ran, right before its real write: a revision changes on every single status write
     * ({@link #applyContainerBackedStatusChange} always calls {@link #newRevision} for it, even
     * when the target status repeats one already in effect), so comparing the override's current
     * revision against that snapshot, inside this one {@code synchronized} call, with no other
     * synchronized method able to interleave in between the comparison and the clear, tells
     * apart "nothing touched it since my guard ran" (safe to clear the stale pre-existing entry,
     * restoring the version to its real freshly-written content) from "something else just wrote a
     * newer one" (leave it alone, whatever it now says is more current than what this publish knew
     * about). Lands as a no-op either way once nothing is left to compare: a caller with
     * {@code expectedRevisionOrNull == null} whose own version still has no override at all
     * finds nothing changed and nothing to clear.
     *
     * <p>Raised by Greptile's review: leaving a newer override alone is correct for the override
     * itself, but a concurrent {@link #disposePackageVersions} landing in that same gap already
     * deleted this version's real sidecar content before the caller's own write restored it; the
     * override staying {@code Disposed} is no longer enough on its own to keep that promise, since
     * a native per-format download route (the documented gap in {@code requireAssetDownloadable}'s
     * own javadoc) consults real sidecar content directly, never this override. When the override
     * changed to specifically {@code Disposed} (not just any newer value), this now also re-runs
     * {@link #deleteContainerBackedVersionAssets} for the exact same version, undoing what the
     * caller's own write just restored and leaving the version exactly as disposal's own caller
     * was already told it would be: real, byte-accounted content included.
     */
    public synchronized void forgetContainerBackedStatusOverrideIfUnchanged(String region, String domain,
            String domainOwner, String repository, String format, String namespace, String packageName,
            String version, String expectedRevisionOrNull) {
        String owner = effectiveOwner(domainOwner);
        String key = packageVersionKey(region, domain, repository, format, namespace,
                accountingPackageName(format, packageName), normalizedContainerBackedVersion(format, version));
        PackageVersionStatusOverride current =
                containerBackedPackageVersionStatusOverrides.get(ownerScopedKey(owner, key));
        String currentRevision = current == null ? null : current.revision();
        if (Objects.equals(currentRevision, expectedRevisionOrNull)) {
            clearContainerBackedStatusOverride(owner, region, domain, repository, format, namespace, packageName,
                    version);
            return;
        }
        if (current != null && "Disposed".equals(current.status())) {
            String repoId = ensureFormatContainerId(format, region, domain, owner, repository);
            RepositorySidecarManager manager = sidecarRegistry.forFormat(format)
                    .orElseThrow(() -> notFound("Package '" + packageName + "' was not found.", packageName,
                            "package"));
            // Fresh, since the content to undo here is whatever the caller's own write just
            // restored, which the disposal that wrote this override could never itself have
            // known to list.
            List<String> freshAssetNames;
            try {
                freshAssetNames = manager.listPackageVersionAssetNames(repoId, domain, repository, namespace,
                        packageName, version);
            } catch (UnsupportedOperationException e) {
                throw new AwsException("InternalServerException", "Disposing a package version of this format "
                        + "is not yet supported by this emulator.", 500);
            }
            // Raised by Greptile's review: this fresh listing is not reliable on its own either.
            // A disposal running concurrently with this exact publish can itself be mid-cleanup
            // right now: for npm specifically, its own packument-removal half (see
            // VerdaccioSidecarClient#deletePackageVersionAsset's own javadoc) can already have
            // landed while its tarball-delete half is still failing, which makes this same fresh
            // listing go blind to a tarball that disposal's own pendingAssetNames still correctly
            // names as real. Overwriting pendingAssetNames with only this fresh list would lose
            // that name outright; the union of both is what a cleanup here, or whatever
            // DisposePackageVersions retry comes after it, actually needs to finish.
            Set<String> assetNamesToClean = new LinkedHashSet<>(current.pendingAssetNames());
            assetNamesToClean.addAll(freshAssetNames);
            List<String> combinedAssetNames = List.copyOf(assetNamesToClean);
            recordPendingAssetNames(owner, region, domain, repository, format, namespace, packageName, version,
                    combinedAssetNames);
            deleteContainerBackedVersionAssets(manager, repoId, owner, region, domain, repository, format,
                    namespace, packageName, version, combinedAssetNames);
        }
    }

    /**
     * Every version of one package that has a status override, by normalized version string (see
     * {@link #normalizedContainerBackedVersion}): the set
     * {@link #containerBackedOverriddenVersionsByPackage} tracks names the versions, and each is
     * then looked up individually in {@link #containerBackedPackageVersionStatusOverrides} itself.
     * Empty for a package nothing has ever called {@link #updatePackageVersionsStatus} or {@link
     * #disposePackageVersions} on, which is every container-backed package before this existed.
     *
     * <p>Public (not just this class's own internal callers) for the same reason {@link
     * #containerBackedOverriddenVersionStatusesByRepository} already is: raised by Greptile's
     * review, a real npm tarball GET names a package directly (unlike pypi's bare filename), so
     * {@code CodeArtifactNpmDataPlane}'s own download-side guard can check this cheaply, in
     * memory, before ever paying for a live Verdaccio packument fetch to resolve which version
     * (if any) a requested filename actually belongs to.
     */
    public Map<String, PackageVersionStatusOverride> containerBackedOverridesForPackage(String owner, String region,
            String domain, String repository, String format, String namespace, String packageName) {
        String accountingName = accountingPackageName(format, packageName);
        Set<String> versions = containerBackedOverriddenVersionsByPackage.get(ownerScopedKey(owner,
                packageKey(region, domain, repository, format, namespace, accountingName)));
        if (versions == null || versions.isEmpty()) {
            return Map.of();
        }
        Map<String, PackageVersionStatusOverride> result = new LinkedHashMap<>();
        for (String version : versions) {
            String versionKey = ownerScopedKey(owner,
                    packageVersionKey(region, domain, repository, format, namespace, accountingName, version));
            PackageVersionStatusOverride override = containerBackedPackageVersionStatusOverrides.get(versionKey);
            if (override != null) {
                result.put(version, override);
            }
        }
        return result;
    }

    /**
     * The versions of one container-backed package that the version list a package manager reads leaves out,
     * keyed as {@link #containerBackedOverridesForPackage} keys them: those whose status is in {@link
     * #LEFT_OFF_PACKAGE_MANAGER_LISTS}. An {@code Unlisted} one stays downloadable all the same; only the list
     * leaves it out. Empty for a package no status change has touched, an in-memory read only.
     */
    public Set<String> containerBackedVersionsLeftOffPackageLists(String owner, String region, String domain,
            String repository, String format, String namespace, String packageName) {
        Set<String> leftOut = new HashSet<>();
        containerBackedOverridesForPackage(owner, region, domain, repository, format, namespace, packageName)
                .forEach((version, override) -> {
                    if (LEFT_OFF_PACKAGE_MANAGER_LISTS.contains(override.status())) {
                        leftOut.add(version);
                    }
                });
        return leftOut;
    }

    /**
     * Every package in this one repository+format that currently carries a status override on any
     * version at all, each by its own version-to-status map, for a caller with no reliable
     * package-version coordinate of its own to look an override up by directly. Raised by
     * Greptile's follow-up review of this PR: a real twine upload's {@code version} form field is
     * optional, and its {@code name} field is no more trustworthy without one, since pypiserver
     * indexes a publish by the uploaded filename itself, never the form ({@code
     * PypiserverSidecarClient#filenameEmbedsVersion}'s own javadoc); a wrong {@code name} field
     * would otherwise have {@code CodeArtifactPypiController#upload} search the wrong package's
     * overrides entirely and never find a real Archived/Disposed one the filename actually names.
     * Only ever answers for a namespace-less format ({@link
     * #containerBackedOverriddenPackagesByRepository}'s own javadoc explains why): the caller
     * matches {@code filename} against whichever of these (package, version) pairs it actually
     * names, trusting this store's own recorded package name over whatever the caller's own
     * request happened to claim. Empty for the overwhelming common case, a repository no one has
     * ever called {@code UpdatePackageVersionsStatus}/{@code DisposePackageVersions} against for
     * this format.
     */
    public synchronized Map<String, Map<String, String>> containerBackedOverriddenVersionStatusesByRepository(
            String region, String domain, String domainOwner, String repository, String format) {
        String owner = effectiveOwner(domainOwner);
        Set<String> packageNames = containerBackedOverriddenPackagesByRepository.get(
                ownerScopedKey(owner, repositoryFormatKey(region, domain, repository, format)));
        if (packageNames == null || packageNames.isEmpty()) {
            return Map.of();
        }
        Map<String, Map<String, String>> result = new LinkedHashMap<>();
        for (String packageName : packageNames) {
            Map<String, PackageVersionStatusOverride> overrides = containerBackedOverridesForPackage(owner, region,
                    domain, repository, format, null, packageName);
            if (!overrides.isEmpty()) {
                Map<String, String> statuses = new LinkedHashMap<>();
                overrides.forEach((version, override) -> statuses.put(version, override.status()));
                result.put(packageName, statuses);
            }
        }
        return result;
    }

    /**
     * Unlike {@code GetPackageVersionAsset}, real CodeArtifact's {@code DescribePackageVersion}
     * response has no asset listing at all (confirmed against the wire model: {@code
     * PackageVersionDescription} has no such member; enumerating a version's files is {@link
     * #listPackageVersionAssets}'s job, a separate action). All this needs
     * from a sidecar (beyond the status override {@link #currentContainerBackedVersionStatus}
     * already resolves) is a yes/no answer to "does this exact version exist," which is cheap for
     * every one of the three: Verdaccio's packument already lists every version it holds,
     * Reposilite's own details API answers directory existence the same way {@link
     * #ensureFormatContainerId}'s readiness probe already relies on, and pypiserver's per-project
     * JSON listing already groups files by version the same way {@code deletePackage} already
     * reads it.
     *
     * <p>Namespace is validated through the same shared {@link #validatePackageCoordinates} every
     * other package-level operation already uses, rather than a one-off maven-only check: a pypi
     * version genuinely has no namespace, so a caller-supplied one must be rejected outright, not
     * silently ignored and echoed back in the response as though it belonged to the package.
     */
    private CodeArtifactPackageVersion describeContainerBackedPackageVersion(String region, String domain,
            String owner, String repository, String format, String namespace, String packageName, String version) {
        validatePackageCoordinates(format, namespace, packageName, "describing a version of");
        RepositorySidecarManager manager = sidecarRegistry.forFormat(format)
                .orElseThrow(() -> notFound("Package version '" + version + "' of package '" + packageName
                        + "' was not found.", version, "package-version"));
        String repoId = resolveContainerIdAndBeginUse(format, region, domain, owner, repository, manager);
        try {
            if (!containerBackedVersionExists(manager, owner, region, domain, repository, format, namespace,
                    packageName, version, repoId)) {
                throw notFound("Package version '" + version + "' of package '" + packageName
                        + "' was not found.", version, "package-version");
            }
            PackageVersionStatusOverride state = currentContainerBackedVersionStatus(owner, region, domain,
                    repository, format, namespace, packageName, version, repoId);
            CodeArtifactPackageVersion pv = new CodeArtifactPackageVersion();
            pv.setDomainName(domain);
            pv.setDomainOwner(owner);
            pv.setRegion(region);
            pv.setRepositoryName(repository);
            pv.setFormat(format);
            pv.setNamespace(namespace);
            pv.setPackageName(packageName);
            pv.setVersion(version);
            pv.setStatus(state.status());
            pv.setRevision(state.revision());
            pv.setOriginType(versionOriginType(region, domain, owner, repository, format, namespace, packageName,
                    version));
            return pv;
        } finally {
            endSidecarUse(manager, repoId);
        }
    }

    /**
     * {@code EXTERNAL} for a version this service's own records show was genuinely retained from
     * an external connection (Maven, npm, pypi, or nuget alike, see {@link
     * #retainedVersionOriginConnection}), {@code INTERNAL} for one created by direct publish.
     * Without this, a retained version's real origin never reaches {@code
     * DescribePackageVersion}/{@code ListPackageVersions} at all, both of which would keep
     * reporting {@code INTERNAL} unconditionally, so filtering either by {@code
     * originType=EXTERNAL} would find nothing even for a version this service itself knows was
     * retained.
     */
    private String versionOriginType(String region, String domain, String owner, String repository, String format,
            String namespace, String packageName, String version) {
        return versionOrigin(region, domain, owner, repository, format, namespace, packageName, version)
                .originType();
    }

    /**
     * {@code originType} plus the domain entry point a caller needs to render it, where the version
     * "originally entered" the domain ({@code DomainEntryPoint}): for {@code EXTERNAL}, the external
     * connection it was fetched through, this repository's or an upstream's; for an {@code INTERNAL}
     * version retained from a same-domain upstream repository (real AWS has no third {@code
     * originType} value for this, confirmed against the live {@code PackageVersionOrigin} API
     * reference, which lists only {@code INTERNAL}/{@code EXTERNAL}/{@code UNKNOWN}), the repository
     * it was published to, as {@code upstreamRepositoryName}, however many upstreams it came
     * through; for a true direct publish, neither is set.
     */
    private record VersionOrigin(String originType, String externalConnectionName, String upstreamRepositoryName) {}

    private VersionOrigin versionOrigin(String region, String domain, String owner, String repository, String format,
            String namespace, String packageName, String version) {
        return confirmedRetainedVersionOriginClaim(region, domain, owner, repository, format, namespace, packageName,
                version)
                .map(c -> c.entryPoint().kind() == RetentionOriginKind.EXTERNAL_CONNECTION
                        ? new VersionOrigin("EXTERNAL", c.entryPoint().name(), null)
                        : new VersionOrigin("INTERNAL", null, c.entryPoint().name()))
                .orElse(new VersionOrigin("INTERNAL", null, null));
    }

    /**
     * Every package a repository holds, for {@code ListPackages}: every format unless
     * {@code requestedFormat} narrows it to one, in which case only that one format's own source
     * is ever touched, container-backed sidecar included: without this, an unfiltered-by-format
     * caller's own lazily-provisioned sidecar containers would stay the real cost of answering
     * "all formats", but a caller who already named one format would otherwise still pay to start
     * every other format's container for nothing, just to filter its packages back out a moment
     * later.
     *
     * <p>{@code generic} is read straight from the stored {@link CodeArtifactPackageVersion}
     * records' own {@code format}/{@code namespace}/{@code packageName} fields (the same technique
     * {@link #genericPackageVersions} already uses for one known package, here scanned
     * repository-wide instead of by one package's own prefix), plus any origin-config-only
     * package's own matching fields on {@link PackageOriginConfig}. Historical NuGet and PyPI
     * origin records without those fields are first repaired from their scoped keys; these formats
     * have no namespace, and {@link #escapeKeySegment}'s escapes recover the package name. Every
     * container-backed format's own new {@link RepositorySidecarManager#listPackages} answers the
     * same for real sidecar content, plus the same origin-config-only union. {@code domainOwner}
     * is threaded through (rather than just the already-resolved {@code owner}) only because
     * {@link #resolveContainerIdAndBeginUse} re-resolves it itself, the same double-resolution
     * {@link #listPackageVersions} already does at its own call site.
     *
     * <p>Raised by Greptile's review: every coordinate here, from every source, is now normalized
     * through {@link #accountingPackageName} before it is ever added to the result set or used as
     * an origin-config lookup key. Without it, a pypi/nuget package whose {@link
     * PackageOriginConfig} was set under its as-typed spelling (case, or pypi's {@code -}/{@code _}/
     * {@code .} variants) would union into a second, spelling-distinct entry alongside the same
     * package's real, sidecar-normalized one, and the config lookup keyed by the normalized
     * spelling would never find a config stored under the raw one, silently falling back to the
     * ALLOW/BLOCK defaults instead of what was actually configured. Resolving every origin config
     * once here, into a map keyed by this same normalized coordinate, is what lets {@link
     * #listPackages} read it correctly regardless of which spelling the config was originally set
     * under.
     */
    private PackagesWithOriginConfigs allPackagesInRepository(String region, String domain, String domainOwner,
            String owner, String repository, String requestedFormat) {
        Set<PackageCoordinate> coordinates = new LinkedHashSet<>();
        Map<PackageCoordinate, PackageOriginConfig> originConfigsByCoordinate = new LinkedHashMap<>();
        String originPrefix = region + "::" + domain + "::" + repository + "::";
        if (requestedFormat == null || "generic".equals(requestedFormat)) {
            for (CodeArtifactPackageVersion pv : packageVersions.scanForAccount(owner,
                    k -> k.startsWith(originPrefix))) {
                coordinates.add(new PackageCoordinate(pv.getFormat(), pv.getNamespace(),
                        accountingPackageName(pv.getFormat(), pv.getPackageName())));
            }
        }
        migrateOriginConfigs(owner);
        for (PackageOriginConfig config : packageOriginConfigs.scanForAccount(owner,
                k -> k.startsWith(originPrefix))) {
            if (config.getFormat() != null
                    && (requestedFormat == null || requestedFormat.equals(config.getFormat()))) {
                PackageCoordinate coordinate = new PackageCoordinate(config.getFormat(), config.getNamespace(),
                        accountingPackageName(config.getFormat(), config.getPackageName()));
                coordinates.add(coordinate);
                packageOriginConfig(owner, packageKey(region, domain, repository, coordinate.format(),
                        coordinate.namespace(), coordinate.packageName()), coordinate.format())
                        .ifPresent(current -> originConfigsByCoordinate.put(coordinate, current));
            }
        }
        for (String format : CONTAINER_BACKED_FORMATS) {
            if (requestedFormat != null && !requestedFormat.equals(format)) {
                continue;
            }
            RepositorySidecarManager manager = sidecarRegistry.forFormat(format).orElse(null);
            if (manager == null) {
                continue;
            }
            String repoId = resolveContainerIdAndBeginUse(format, region, domain, domainOwner, repository, manager);
            try {
                for (RepositorySidecarManager.PackageIdentifier id : manager.listPackages(repoId, domain,
                        repository)) {
                    coordinates.add(new PackageCoordinate(format, id.namespace(),
                            accountingPackageName(format, id.packageName())));
                }
            } catch (UnsupportedOperationException e) {
                throw new AwsException("InternalServerException", "Listing " + format + " packages is not yet "
                        + "supported by this emulator.", 500);
            } finally {
                endSidecarUse(manager, repoId);
            }
            // Raised by Greptile's review: disposing a container-backed package's last version
            // deletes its real sidecar content, so the sidecar's own listing above no longer names
            // it at all, but updatePackageVersionsStatus/disposePackageVersions leave a status
            // override behind specifically so ListPackageVersions/DescribePackageVersion can keep
            // answering Disposed/Archived for it. Without this, a package with no origin
            // configuration either (nothing else to keep it in the union) would silently disappear
            // from ListPackages the moment its last version was disposed. Only ever adds something
            // for npm/pypi/nuget (see containerBackedOverriddenVersionStatusesByRepository's own
            // javadoc for why its index is namespace-less only); the same gap for maven or a scoped
            // npm package, both of which always carry a namespace, is not closed here.
            for (String packageName : containerBackedOverriddenVersionStatusesByRepository(region, domain,
                    domainOwner, repository, format).keySet()) {
                coordinates.add(new PackageCoordinate(format, null, packageName));
            }
        }
        return new PackagesWithOriginConfigs(new ArrayList<>(coordinates), originConfigsByCoordinate);
    }

    /**
     * Sorts the same way {@link #packageVersionSortCursor} does for its own action, as an opaque
     * cursor: {@code ListPackages} has no {@code sortBy} parameter at all in the wire model (unlike
     * {@code ListPackageVersions}' {@code PUBLISHED_TIME}), so alphabetical by format, then
     * namespace, then package name is the best-justified deterministic order available, not an
     * AWS-confirmed one.
     *
     * <p>Raised by Greptile's review: joining the three fields with a plain {@code ::} the way an
     * earlier version of this method did collides for two different coordinates whose namespace
     * and package name happen to straddle that same separator differently, e.g. namespace
     * {@code a::b} with package {@code c} against namespace {@code a} with package {@code b::c};
     * {@code Pagination}'s own resume logic (strictly-greater-cursor) would then skip whichever of
     * the two sorts second. Each field is now escaped through {@link #escapeKeySegment}, the same
     * helper this service's own storage keys already use for exactly this collision, before being
     * joined.
     */
    private static String packageSortCursor(PackageSummaryEntry entry) {
        return escapeKeySegment(entry.format()) + "::" + escapeKeySegment(entry.namespace()) + "::"
                + escapeKeySegment(entry.packageName());
    }

    /**
     * Lists every package a repository holds, across every format at once unless {@code format}
     * filters to one. {@code namespace} is a prefix filter exactly like {@code packagePrefix} (its
     * own doc: "although this option is called --namespace and not --namespace-prefix, it has
     * prefix-matching behavior"), and real AWS rejects it when {@code format} is omitted ("Using
     * --namespace by itself results in an error," the User Guide's own documented search-option
     * combination rule): {@code format} combined with a namespace-less format (pypi, nuget) is
     * still accepted, since nothing in that same rule singles it out, it just can never match
     * anything, the same way a {@code packagePrefix} nothing matches returns empty rather than an
     * error.
     *
     * <p>{@code publish}/{@code upstream} filter against each package's own resolved restriction
     * (its {@link PackageOriginConfig} if one was ever set, else CodeArtifact's documented default
     * of publish {@code ALLOW}, upstream {@code BLOCK}), the same resolution {@link
     * #describePackage} already does for one known package.
     *
     * <p>Default page size is 100 (the User Guide's own stated default), not the 50 {@code
     * ListPackageVersions} uses: a real, AWS-documented difference between the two actions, not
     * an oversight copying one convention over the other.
     */
    public ListPackagesResult listPackages(String region, String domain, String domainOwner, String repository,
            String format, String namespace, String packagePrefix, Integer maxResults, String nextToken,
            String publish, String upstream) {
        requireNonBlank(domain, "domain");
        requireNonBlank(repository, "repository");
        if (format != null && !PACKAGE_FORMATS.contains(format)) {
            throw validation("format must be one of " + PACKAGE_FORMATS + ".");
        }
        if (namespace != null) {
            if (format == null) {
                throw validation("format must be specified when namespace is provided.");
            }
            validatePackageToken("namespace", namespace);
        }
        if (packagePrefix != null) {
            validatePackageToken("packagePrefix", packagePrefix);
        }
        if (publish != null && !ORIGIN_RESTRICTION_VALUES.contains(publish)) {
            throw validation("publish must be one of " + ORIGIN_RESTRICTION_VALUES + ".");
        }
        if (upstream != null && !ORIGIN_RESTRICTION_VALUES.contains(upstream)) {
            throw validation("upstream must be one of " + ORIGIN_RESTRICTION_VALUES + ".");
        }
        String owner = effectiveOwner(domainOwner);
        requireRepository(owner, repositoryKey(region, domain, repository), repository);

        List<PackageSummaryEntry> entries = new ArrayList<>();
        PackagesWithOriginConfigs packages = allPackagesInRepository(region, domain, domainOwner, owner, repository,
                format);
        for (PackageCoordinate coordinate : packages.coordinates()) {
            if (namespace != null
                    && (coordinate.namespace() == null || !coordinate.namespace().startsWith(namespace))) {
                continue;
            }
            if (packagePrefix != null && !coordinate.packageName().startsWith(packagePrefix)) {
                continue;
            }
            // Resolved from the same normalized map allPackagesInRepository already built, rather
            // than a fresh key lookup here: see that method's own javadoc for why a direct lookup
            // keyed by this (already normalized) coordinate could otherwise miss a config stored
            // under its caller's original, un-normalized spelling.
            Optional<PackageOriginConfig> config = Optional.ofNullable(
                    packages.originConfigsByCoordinate().get(coordinate));
            // The discovery pass already migrated NuGet/PyPI aliases. Read remaining metadata-free
            // records directly without rescanning every origin key for each unconfigured package.
            if (config.isEmpty()) {
                config = packageOriginConfigs.getForAccount(owner, packageKey(region, domain, repository,
                        coordinate.format(), coordinate.namespace(), coordinate.packageName()));
            }
            String publishRestriction = config.map(PackageOriginConfig::getPublishRestriction).orElse("ALLOW");
            String upstreamRestriction = config.map(PackageOriginConfig::getUpstreamRestriction).orElse("BLOCK");
            if (publish != null && !publish.equals(publishRestriction)) {
                continue;
            }
            if (upstream != null && !upstream.equals(upstreamRestriction)) {
                continue;
            }
            entries.add(new PackageSummaryEntry(coordinate.format(), coordinate.namespace(),
                    coordinate.packageName(), publishRestriction, upstreamRestriction));
        }
        PaginatedResult<PackageSummaryEntry> page = Pagination.paginate(entries,
                CodeArtifactService::packageSortCursor, maxResults, nextToken, 100, 1000, "ValidationException");
        return new ListPackagesResult(page.items(), page.nextToken());
    }

    /**
     * Floci never ingests packages from an upstream source, so every package it holds was first
     * published directly. That is the one case where CodeArtifact's default origin controls are
     * publish ALLOW and upstream BLOCK; a package a caller has configured via
     * {@link #putPackageOriginConfiguration} carries whatever restrictions were set there instead.
     */
    public record PackageDescription(String format, String namespace, String packageName,
                                     String publishRestriction, String upstreamRestriction) {}

    private Optional<PackageOriginConfig> packageOriginConfig(String owner, String key, String format) {
        migrateOriginConfigs(owner);
        return packageOriginConfigs.getForAccount(owner, key);
    }

    private synchronized void migrateOriginConfigs(String owner) {
        if (migratedOriginConfigAccounts.contains(owner)) {
            return;
        }
        Map<String, List<String>> aliasesByCanonicalKey = new LinkedHashMap<>();
        for (String storedKey : packageOriginConfigs.keysForAccount(owner).stream().sorted().toList()) {
            String[] parts = storedKey.split("::", -1);
            if (parts.length != 6 || !parts[4].isEmpty()
                    || (!"nuget".equals(parts[3]) && !"pypi".equals(parts[3]))) {
                continue;
            }
            String key = storedKey.substring(0, storedKey.lastIndexOf("::") + 2)
                    + accountingPackageName(parts[3], parts[5]);
            aliasesByCanonicalKey.computeIfAbsent(key, ignored -> new ArrayList<>()).add(storedKey);
        }
        for (Map.Entry<String, List<String>> entry : aliasesByCanonicalKey.entrySet()) {
            String key = entry.getKey();
            String format = key.split("::", -1)[3];
            PackageOriginConfig canonical = packageOriginConfigs.getForAccount(owner, key).orElse(null);
            PackageOriginConfig migrated = canonical == null ? null : originConfigWithCoordinates(canonical, key, format);
            if (canonical == null) {
                for (String legacyKey : entry.getValue()) {
                    PackageOriginConfig legacy = packageOriginConfigs.getForAccount(owner, legacyKey).orElse(null);
                    if (legacy == null) {
                        continue;
                    }
                    if (migrated == null) {
                        migrated = originConfigWithCoordinates(legacy, key, format);
                    } else {
                        if ("BLOCK".equals(legacy.getPublishRestriction())) {
                            migrated.setPublishRestriction("BLOCK");
                        }
                        if ("BLOCK".equals(legacy.getUpstreamRestriction())) {
                            migrated.setUpstreamRestriction("BLOCK");
                        }
                    }
                }
            }
            if (migrated == null) {
                continue;
            }
            // Persist repaired coordinates before deleting aliases; unchanged canonical records are already durable.
            if (canonical == null || !Objects.equals(canonical.getFormat(), migrated.getFormat())
                    || !Objects.equals(canonical.getNamespace(), migrated.getNamespace())
                    || !Objects.equals(canonical.getPackageName(), migrated.getPackageName())) {
                packageOriginConfigs.putForAccount(owner, key, migrated);
            }
            for (String legacyKey : entry.getValue()) {
                if (!legacyKey.equals(key)) {
                    packageOriginConfigs.deleteForAccount(owner, legacyKey);
                }
            }
        }
        migratedOriginConfigAccounts.add(owner);
    }

    private PackageOriginConfig originConfigWithCoordinates(PackageOriginConfig config, String key, String format) {
        String name = key.substring(key.lastIndexOf("::") + 2).replace("#b", "\\").replace("#c", ":");
        return new PackageOriginConfig(config.getPublishRestriction(), config.getUpstreamRestriction(),
                format, null, name);
    }

    public PackageDescription describePackage(String region, String domain, String domainOwner, String repository,
                                              String format, String namespace, String packageName) {
        validatePackageCoordinates(format, namespace, packageName, "describing");
        requireNonBlank(domain, "domain");
        requireNonBlank(repository, "repository");
        String owner = effectiveOwner(domainOwner);
        requireRepository(owner, repositoryKey(region, domain, repository), repository);
        String originKey = packageKey(region, domain, repository, format, namespace,
                accountingPackageName(format, packageName));
        Optional<PackageOriginConfig> originConfig = packageOriginConfig(owner, originKey, format);
        // PutPackageOriginConfiguration can be called on a package with no versions yet, creating
        // it with no versions (its own documented behavior): a stored config, even with zero
        // versions behind it, already proves the package exists, and the && below must short-circuit
        // on originConfig.isEmpty() before packageExistsViaVersionsOrSidecar ever runs. For a
        // container-backed format that call would otherwise start the real Maven/npm/pypi/nuget sidecar
        // container (its own ensureReady lazily provisions one) just to answer a DescribePackage for
        // a package nothing was ever actually published to.
        if (originConfig.isEmpty()
                && !packageExistsViaVersionsOrSidecar(region, domain, owner, repository, format, namespace,
                        packageName)) {
            throw notFound("Package '" + packageName + "' was not found.", packageName, "package");
        }
        String publishRestriction = originConfig.map(PackageOriginConfig::getPublishRestriction).orElse("ALLOW");
        String upstreamRestriction = originConfig.map(PackageOriginConfig::getUpstreamRestriction).orElse("BLOCK");
        return new PackageDescription(format, namespace, packageName, publishRestriction, upstreamRestriction);
    }

    /**
     * Sets the publish/upstream origin-control restrictions for a package. Unlike every other
     * package-level operation here, this one does not require the package to already exist:
     * AWS documents that calling it on a package with no versions yet creates the package (with
     * no versions) and applies the requested restrictions, specifically so a caller can lock down
     * a package (block direct publish, block upstream ingestion, or both) before anything is ever
     * published to it or connected to the repository.
     *
     * <p>{@code synchronized} for the same reason every other package-mutating method here is:
     * {@link #publishPackageVersion} reads this same record to decide whether to allow a publish,
     * and must never see a half-applied write.
     */
    public synchronized PackageDescription putPackageOriginConfiguration(String region, String domain,
            String domainOwner, String repository, String format, String namespace, String packageName,
            String publishRestriction, String upstreamRestriction) {
        validatePackageCoordinates(format, namespace, packageName, "setting the origin configuration of");
        // Both restrictions are required (the API reference: "You must include both the desired
        // upstream and publish restrictions"), and package groups' extra ALLOW_SPECIFIC_REPOSITORIES
        // / INHERIT values do not apply to a plain package's own restrictions. Set.of's own
        // contains(null) throws rather than returning false, so a missing value needs its own
        // null check first rather than falling into the membership test.
        if (publishRestriction == null || !ORIGIN_RESTRICTION_VALUES.contains(publishRestriction)) {
            throw validation("restrictions.publish must be one of " + ORIGIN_RESTRICTION_VALUES + ".");
        }
        if (upstreamRestriction == null || !ORIGIN_RESTRICTION_VALUES.contains(upstreamRestriction)) {
            throw validation("restrictions.upstream must be one of " + ORIGIN_RESTRICTION_VALUES + ".");
        }
        requireNonBlank(domain, "domain");
        requireNonBlank(repository, "repository");
        String owner = effectiveOwner(domainOwner);
        requireRepository(owner, repositoryKey(region, domain, repository), repository);
        // accountingPackageName, not the raw packageName: nuget/pypi names are case/punctuation
        // normalized everywhere else this service tracks a package (see that method's own
        // javadoc), and every other packageOriginConfigs reader (isUpstreamRetentionBlocked,
        // describePackage, deletePackage, publishPackageVersion's own BLOCK check) now keys by the
        // same normalized spelling, so a restriction set under one casing is found under any other.
        String key = packageKey(region, domain, repository, format, namespace,
                accountingPackageName(format, packageName));
        migrateOriginConfigs(owner);
        packageOriginConfigs.putForAccount(owner, key, new PackageOriginConfig(publishRestriction,
                upstreamRestriction, format, namespace, packageName));
        return new PackageDescription(format, namespace, packageName, publishRestriction, upstreamRestriction);
    }

    /**
     * Whether retaining a package version from an upstream/external source must be refused for
     * {@code packageName}: {@code true} when an explicit {@code upstream: BLOCK} is on record,
     * exactly like {@link #publishPackageVersion}'s own {@code publish: BLOCK} check, but also
     * when no configuration was ever saved <em>and</em> the package already has a real version:
     * no saved configuration does not always mean a brand-new package. A direct Maven deploy
     * never writes an explicit configuration at all (see {@link #publishPackageVersion}'s own
     * {@code publishRestriction} lookup, which defaults the same way), yet its real, documented
     * default is {@code upstream: BLOCK}, the same default {@link #describePackage} already
     * reports for it. Treating "no configuration" as universally unblocked would let a later
     * retention attempt import a public version into a package {@code DescribePackage} itself
     * already reports as blocked, then overwrite its defaults to {@code publish: BLOCK}/{@code
     * upstream: ALLOW} as though it had never been published directly at all. Only a package
     * genuinely never seen before (no configuration, no existing version) defaults to unblocked.
     *
     * <p>A standard container-backed import writes its first asset, making {@code
     * packageExistsViaVersionsOrSidecar} true, well before its own {@code finally} block finishes
     * and saves {@code upstream: ALLOW} as the package's default (see {@link
     * #ensureRetainedPackageOriginDefault}'s own javadoc). A second, concurrent request for a
     * different file or version of the very same in-progress import would otherwise read that
     * in-between state as a directly-published package and get wrongly refused. An in-flight or
     * confirmed retention claim already existing for <em>any</em> version of this exact package
     * (see {@link #claimRetainedVersionOrigin}) is checked first: it can only exist at all
     * because some earlier attempt already got past this exact check while the package had no
     * real content yet, so it is itself the proof this package's real origin is external,
     * without weakening the default block a package that has never had such a claim, and so can
     * only have gotten real content from a direct publish, still gets.
     *
     * <p>Once the package's own setting resolves to allowed, this also defers to the package's
     * associated package group's {@code groupRestrictionType} mode (the caller passes {@code
     * EXTERNAL_UPSTREAM} for an external-connection retention attempt, {@code INTERNAL_UPSTREAM}
     * for a same-domain upstream-repository one, see {@link RetentionOriginKind}), the same
     * "{@code BLOCK} always wins over {@code ALLOW}" interaction {@link #publishPackageVersion}'s
     * own group check applies for {@code PUBLISH} (see that method's own javadoc). A weak pattern
     * match (see {@link PackageGroupPatterns}' own javadoc) is blocked outright here too,
     * regardless of which restriction type applies: the User Guide's package group
     * pattern-matching page states the weak-match block applies to a package "being pulled from
     * upstreams or published," generically, not scoped to {@code PUBLISH} or to one upstream kind
     * by name.
     */
    public boolean isUpstreamRetentionBlocked(String region, String domain, String domainOwner, String repository,
            String format, String namespace, String packageName, String groupRestrictionType) {
        String owner = effectiveOwner(domainOwner);
        // accountingPackageName, not the raw packageName (found by Greptile's review): a nuget
        // client's own native route always lowercases the id, while an operator setting
        // PutPackageOriginConfiguration through the management API may well type it in its
        // original display casing; without this, upstream: BLOCK set one way would silently never
        // match a request spelled the other.
        String key = packageKey(region, domain, repository, format, namespace,
                accountingPackageName(format, packageName));
        Optional<PackageOriginConfig> config = packageOriginConfig(owner, key, format);
        boolean packageLevelBlocked;
        if (config.isPresent()) {
            packageLevelBlocked = "BLOCK".equals(config.get().getUpstreamRestriction());
        } else if (hasRetainedVersionOriginClaimForAnyVersion(region, domain, owner, repository, format, namespace,
                packageName)) {
            packageLevelBlocked = false;
        } else {
            packageLevelBlocked = packageExistsViaVersionsOrSidecar(region, domain, owner, repository, format,
                    namespace, packageName);
        }
        if (packageLevelBlocked) {
            return true;
        }
        List<PackageGroup> groupsInDomain = allPackageGroupsInDomain(owner, region, domain);
        Optional<AssociatedGroupMatch> associatedGroup = findAssociatedGroup(groupsInDomain,
                PackageGroupPatterns.packagePath(format, namespace, packageName));
        if (associatedGroup.isEmpty()) {
            return false;
        }
        if (associatedGroup.get().strength() == PackageGroupPatterns.MatchStrength.WEAK) {
            return true;
        }
        return !groupAllowsRestriction(groupsInDomain, associatedGroup.get().group(), groupRestrictionType,
                repository);
    }

    /**
     * Whether any version of {@code packageName}, under any connection, currently has or has ever
     * had an entry in {@link #retainedVersionOriginConnections}: {@code true} for an
     * in-flight claim just as much as a confirmed one, since {@link #isUpstreamRetentionBlocked}'s
     * own caller (see its javadoc) needs to know an external import is under way before it ever
     * writes anything a confirmed-only check could see.
     */
    private boolean hasRetainedVersionOriginClaimForAnyVersion(String region, String domain, String owner,
            String repository, String format, String namespace, String packageName) {
        String prefix = ownerScopedKey(owner, packageKey(region, domain, repository, format, namespace,
                accountingPackageName(format, packageName))) + "::";
        return retainedVersionOriginConnections.keySet().stream().anyMatch(k -> k.startsWith(prefix));
    }

    /**
     * Writes {@code publish: BLOCK, upstream: ALLOW} as {@code packageName}'s origin
     * configuration the first time any of its versions is retained from an upstream/external
     * source, matching the User Guide's own documented default ("Default package origin control
     * settings": "If the first package version is ingested from a public source, the settings
     * will be Publish: BLOCK and Upstream: ALLOW"). A no-op once any configuration already
     * exists, explicit or written by an earlier retention, so a caller's own {@code
     * PutPackageOriginConfiguration} call, or an earlier retained version's own default, is never
     * silently overwritten. Without this, {@link #describePackage}/{@link #listPackages} would
     * report the direct-publish default ({@code publish: ALLOW, upstream: BLOCK}) for a package
     * that in fact arrived the other way, and a second retention attempt for the same package
     * would read as blocked the moment this service started honoring {@code upstream: BLOCK} at
     * all.
     *
     * <p>Checks that the repository itself still exists, the same way {@link
     * #recordContainerBackedAssetBytes} already does: {@code DeleteRepository} removes a
     * repository's {@code packageOriginConfigs} entries directly rather than through this fence,
     * so the package-level fence check below cannot by itself catch an import finishing after
     * the repository was deleted and remains absent. A sidecar importer also checks the original
     * container id through {@link #ensureRetainedPackageOriginDefaultIfCurrentRepository}, since
     * an existence check alone cannot distinguish a same-name replacement.
     */
    public synchronized void ensureRetainedPackageOriginDefault(String region, String domain, String domainOwner,
            String repository, String format, String namespace, String packageName, long packageFenceSnapshot) {
        String owner = effectiveOwner(domainOwner);
        if (repositories.getForAccount(owner, repositoryKey(region, domain, repository)).isEmpty()) {
            return;
        }
        // accountingPackageName, not the raw packageName: currentContainerBackedPackageFence
        // (which produced packageFenceSnapshot, see this method's own caller) and deletePackage's
        // own fence bump both key by the normalized spelling already; without this, this fence
        // check here could compare against the wrong entry entirely for a caller that ever passed
        // this a non-normalized nuget/pypi name, silently skipping the default write below.
        String key = packageKey(region, domain, repository, format, namespace,
                accountingPackageName(format, packageName));
        // Without this fence check, a DeletePackage that completed after the importer's own fence
        // snapshot but before this call runs would have its removal of the package silently
        // undone, recreating settings for a package whose real content is already gone, the same
        // way every other write into this state already guards against (recordContainerBackedAssetBytes's
        // own check, right below the one case that still differs: a deleted package genuinely has
        // no configuration left to find, so an empty read here does not by itself mean this call
        // is safe to proceed).
        long currentFence = containerBackedPackageDeletionFence.getOrDefault(ownerScopedKey(owner, key), 0L);
        if (currentFence != packageFenceSnapshot) {
            return;
        }
        if (packageOriginConfig(owner, key, format).isPresent()) {
            return;
        }
        packageOriginConfigs.putForAccount(owner, key,
                new PackageOriginConfig("BLOCK", "ALLOW", format, namespace, packageName));
    }

    private boolean isCurrentRepositorySidecar(String owner, String region, String domain, String repository,
            String format, String repositoryContainerId) {
        if (repositoryContainerId == null) {
            return false;
        }
        return repositories.getForAccount(owner, repositoryKey(region, domain, repository))
                .map(current -> repositoryContainerId.equals(current.getSidecarContainerIds().get(format)))
                .orElse(false);
    }

    /** Checks the repository generation and writes the default under the same deletion monitor. */
    public synchronized void ensureRetainedPackageOriginDefaultIfCurrentRepository(String region, String domain,
            String domainOwner, String repository, String format, String namespace, String packageName,
            long packageFenceSnapshot, String repositoryContainerId) {
        String owner = effectiveOwner(domainOwner);
        if (!isCurrentRepositorySidecar(owner, region, domain, repository, format, repositoryContainerId)) {
            return;
        }
        ensureRetainedPackageOriginDefault(region, domain, owner, repository, format, namespace, packageName,
                packageFenceSnapshot);
    }

    /**
     * The {@code public:maven-*} external connection name a Maven package version was genuinely
     * retained from, or {@link Optional#empty()} if it has never been retained at all (either
     * published directly, never seen before, or only ever tried and never confirmed; see {@link
     * RetainedVersionOriginClaim#confirmed}). Deliberately does not report a claim still only
     * held by an in-flight attempt: nothing has genuinely been retained under it yet, so {@code
     * false} here is the correct answer for a caller asking "is this version already retained",
     * not just a conservative one.
     */
    public Optional<String> mavenRetainedVersionOriginConnection(String region, String domain, String domainOwner,
            String repository, String namespace, String packageName, String version) {
        return retainedVersionOriginConnection(region, domain, domainOwner, repository, "maven", namespace,
                packageName, version);
    }

    /**
     * Generic sibling of {@link #mavenRetainedVersionOriginConnection}, for any container-backed
     * format (npm, pypi, nuget) whose own external-connection importer claims and confirms a
     * retention origin through {@link #claimRetainedVersionOrigin}/{@link
     * #finishRetainedVersionOriginAttempt} the same way Maven's own does. Only ever reports a name
     * for a confirmed {@link RetentionOriginKind#EXTERNAL_CONNECTION} claim, exactly as before this
     * method had to tell that kind apart from {@link RetentionOriginKind#UPSTREAM_REPOSITORY} at
     * all (see {@link #retainedUpstreamRepositoryOrigin} for that kind's own equivalent lookup).
     */
    public Optional<String> retainedVersionOriginConnection(String region, String domain, String domainOwner,
            String repository, String format, String namespace, String packageName, String version) {
        String owner = effectiveOwner(domainOwner);
        return confirmedRetainedVersionOriginClaim(region, domain, owner, repository, format, namespace, packageName,
                version)
                .filter(c -> c.originKind() == RetentionOriginKind.EXTERNAL_CONNECTION)
                .map(RetainedVersionOriginClaim::originName);
    }

    /**
     * {@link RetentionOriginKind#UPSTREAM_REPOSITORY} counterpart of {@link
     * #retainedVersionOriginConnection}: the name of the same-domain upstream repository a package
     * version was genuinely retained from, or {@link Optional#empty()} for anything else (never
     * retained at all, or retained from an external connection instead).
     */
    public Optional<String> retainedUpstreamRepositoryOrigin(String region, String domain, String domainOwner,
            String repository, String format, String namespace, String packageName, String version) {
        String owner = effectiveOwner(domainOwner);
        return confirmedRetainedVersionOriginClaim(region, domain, owner, repository, format, namespace, packageName,
                version)
                .filter(c -> c.originKind() == RetentionOriginKind.UPSTREAM_REPOSITORY)
                .map(RetainedVersionOriginClaim::originName);
    }

    private Optional<RetainedVersionOriginClaim> confirmedRetainedVersionOriginClaim(String region, String domain,
            String owner, String repository, String format, String namespace, String packageName, String version) {
        String key = packageVersionKey(region, domain, repository, format, namespace,
                accountingPackageName(format, packageName), normalizedContainerBackedVersion(format, version));
        return Optional.ofNullable(retainedVersionOriginConnections.get(ownerScopedKey(owner, key)))
                .filter(RetainedVersionOriginClaim::confirmed);
    }

    /**
     * The outcome of {@link #claimMavenRetainedVersionOrigin}: {@code claimed} is {@code false}
     * only when a different connection already holds the claim, or the fence no longer matched,
     * in which case {@code episodeId} is meaningless and must not be used. A {@code true} result
     * must be matched, exactly once, by a later call to {@link
     * #finishMavenRetainedVersionOriginAttempt} passing this exact {@code episodeId} back.
     */
    public record MavenClaimOutcome(boolean claimed, long episodeId) {
    }

    /**
     * Atomically claims {@code version}'s retention origin for {@code externalConnectionName},
     * checked under the same fence {@code packageFenceSnapshot} was taken against (see {@link
     * #currentContainerBackedPackageFence}'s own javadoc). The caller may proceed to fetch and
     * write assets under this connection when {@link MavenClaimOutcome#claimed} is {@code true}:
     * either this is the first claim for the version (a fresh {@link
     * RetainedVersionOriginClaim#episodeId} is assigned), or it was already claimed under
     * the exact same connection and the exact same still-live episode (an idempotent retry, or a
     * concurrent request for the same version and source), in which case this attempt is added to
     * that episode's own {@link RetainedVersionOriginClaim#inFlightAttempts} count. {@code
     * claimed} is {@code false} when a different connection already holds the claim, or the fence
     * no longer matches (the repository or package was deleted since the snapshot was taken).
     *
     * <p>Claims the origin atomically, before any network fetch or write happens at all, so the
     * loser of a race between two concurrent imports for the same version, under two different
     * connections, never writes anything in the first place, rather than both passing a
     * read-then-write check and both writing real bytes before either recorded anything, mixing
     * assets from two different public sources into one version, exactly what AWS's own "checking
     * asset origins" rule exists to prevent.
     *
     * <p>Counting in-flight attempts, rather than a plain claim-or-reject flag, keeps the claim
     * reserved for its connection as long as any attempt, confirmed or not, is still holding it:
     * one attempt's own cleanup (see {@link #finishMavenRetainedVersionOriginAttempt}) must not
     * remove a claim a sibling attempt under the same connection is still relying on, which would
     * otherwise reopen a window for a third attempt to claim the version under a newly-swapped
     * connection while the first is still mid-fetch.
     *
     * <p>{@code episodeId}, returned here and required back by {@link
     * #finishMavenRetainedVersionOriginAttempt}, gives every claim episode an identity a
     * same-named replacement can never share: once an entire episode is torn down (every attempt
     * finishes with nothing confirmed, or a delete removes the map entry outright) and a brand
     * new episode is claimed under the exact same connection name, a stray finish call from the
     * old episode arriving late would otherwise be indistinguishable, by connection name alone,
     * from a legitimate finish of the new one.
     */
    public synchronized MavenClaimOutcome claimMavenRetainedVersionOrigin(String region, String domain,
            String domainOwner, String repository, String namespace, String packageName, String version,
            String originName, RetentionOriginKind originKind, long packageFenceSnapshot) {
        RetainedVersionOriginClaimOutcome outcome = claimRetainedVersionOrigin(region, domain, domainOwner,
                repository, "maven", namespace, packageName, version, originName, originKind, packageFenceSnapshot);
        return new MavenClaimOutcome(outcome.claimed(), outcome.episodeId());
    }

    /**
     * The outcome of {@link #claimRetainedVersionOrigin}: {@code claimed} is {@code false} only
     * when a different connection already holds the claim, or the fence no longer matched, in
     * which case {@code episodeId} is meaningless and must not be used. A {@code true} result
     * must be matched, exactly once, by a later call to {@link
     * #finishRetainedVersionOriginAttempt} passing this exact {@code episodeId} back.
     */
    public record RetainedVersionOriginClaimOutcome(boolean claimed, long episodeId) {
    }

    /**
     * Generic sibling of {@link #claimMavenRetainedVersionOrigin}, parameterized by {@code
     * format} so npm/pypi/nuget's own external-connection importers can claim a retention origin
     * the exact same way, atomically and before any real network fetch, closing the same
     * mixed-origin race for their own format that Maven's own method already closes for Maven
     * (see that method's own javadoc for the full race this prevents).
     */
    public synchronized RetainedVersionOriginClaimOutcome claimRetainedVersionOrigin(String region, String domain,
            String domainOwner, String repository, String format, String namespace, String packageName,
            String version, String originName, RetentionOriginKind originKind, long packageFenceSnapshot) {
        String owner = effectiveOwner(domainOwner);
        String accountingName = accountingPackageName(format, packageName);
        String packageKeyStr = packageKey(region, domain, repository, format, namespace, accountingName);
        long currentFence = containerBackedPackageDeletionFence.getOrDefault(ownerScopedKey(owner, packageKeyStr),
                0L);
        if (currentFence != packageFenceSnapshot) {
            return new RetainedVersionOriginClaimOutcome(false, 0L);
        }
        String key = ownerScopedKey(owner, packageVersionKey(region, domain, repository, format, namespace,
                accountingName, normalizedContainerBackedVersion(format, version)));
        RetainedVersionOriginClaim existing = retainedVersionOriginConnections.get(key);
        if (existing == null) {
            long episodeId = retainedVersionOriginEpisodeCounter.incrementAndGet();
            EntryPoint entryPoint = originKind == RetentionOriginKind.EXTERNAL_CONNECTION
                    ? new EntryPoint(originKind, originName)
                    : entryPointThrough(owner, region, domain, originName, format, namespace, packageName, version);
            retainedVersionOriginConnections.put(key,
                    new RetainedVersionOriginClaim(originName, originKind, 1, false, episodeId, entryPoint));
            return new RetainedVersionOriginClaimOutcome(true, episodeId);
        }
        if (!existing.originName().equals(originName) || existing.originKind() != originKind) {
            return new RetainedVersionOriginClaimOutcome(false, 0L);
        }
        retainedVersionOriginConnections.put(key, new RetainedVersionOriginClaim(originName, originKind,
                existing.inFlightAttempts() + 1, existing.confirmed(), existing.episodeId(), existing.entryPoint()));
        return new RetainedVersionOriginClaimOutcome(true, existing.episodeId());
    }

    /**
     * The exactly-once counterpart to a {@code claimed}-true {@link #claimMavenRetainedVersionOrigin}
     * call for the same version, passing back the exact {@code episodeId} that call returned:
     * marks the claim confirmed if {@code importedAnything} is {@code true} (this attempt, or an
     * earlier sibling in the same episode, genuinely wrote real content under it), then removes
     * this attempt from the episode's own in-flight count. The claim itself is only ever removed
     * once no attempt is left holding it <em>and</em> it was never confirmed by any of them;
     * otherwise it stays, so a sibling attempt still mid-fetch in the same episode keeps seeing
     * its own claim intact, and a version that genuinely has real content stays reserved for its
     * one true origin forever. A claim already gone, or now on a different episode (the one this
     * call was issued for already torn down and replaced, see this method's own javadoc on {@link
     * #claimMavenRetainedVersionOrigin}), is left alone: this attempt's own claim must have
     * already been rejected or otherwise accounted for, and a same-named replacement episode is
     * never mistaken for it.
     */
    public synchronized void finishMavenRetainedVersionOriginAttempt(String region, String domain,
            String domainOwner, String repository, String namespace, String packageName, String version,
            long episodeId, boolean importedAnything) {
        finishRetainedVersionOriginAttempt(region, domain, domainOwner, repository, "maven", namespace, packageName,
                version, episodeId, importedAnything);
    }

    /**
     * Generic sibling of {@link #finishMavenRetainedVersionOriginAttempt}, parameterized by
     * {@code format}, for the exactly-once counterpart to a {@code claimed}-true {@link
     * #claimRetainedVersionOrigin} call under any container-backed format.
     */
    public synchronized void finishRetainedVersionOriginAttempt(String region, String domain, String domainOwner,
            String repository, String format, String namespace, String packageName, String version, long episodeId,
            boolean importedAnything) {
        String owner = effectiveOwner(domainOwner);
        String key = ownerScopedKey(owner, packageVersionKey(region, domain, repository, format, namespace,
                accountingPackageName(format, packageName), normalizedContainerBackedVersion(format, version)));
        RetainedVersionOriginClaim existing = retainedVersionOriginConnections.get(key);
        if (existing == null || existing.episodeId() != episodeId) {
            return;
        }
        boolean confirmed = existing.confirmed() || importedAnything;
        int remaining = Math.max(existing.inFlightAttempts() - 1, 0);
        if (remaining == 0 && !confirmed) {
            retainedVersionOriginConnections.remove(key);
        } else {
            // Read again as the claim is confirmed: the upstream's own claim may have been confirmed,
            // or given up, since this one was taken.
            EntryPoint entryPoint = confirmed && !existing.confirmed()
                    && existing.originKind() == RetentionOriginKind.UPSTREAM_REPOSITORY
                    ? entryPointThrough(owner, region, domain, existing.originName(), format, namespace, packageName,
                            version)
                    : existing.entryPoint();
            retainedVersionOriginConnections.put(key, new RetainedVersionOriginClaim(
                    existing.originName(), existing.originKind(), remaining, confirmed, episodeId, entryPoint));
        }
    }

    /**
     * The outcome of {@link #deployMavenAssetUnderVersionFence}: {@code fenceMatched} is {@code
     * false} only when the version's fence had already moved before the write was even
     * attempted, in which case {@code outcome} is always {@code null}; otherwise {@code outcome}
     * is whatever {@link ReposiliteSidecarClient#deployArtifact} returned, or {@code null} if
     * that call itself failed.
     */
    public record MavenDeployAttemptResult(boolean fenceMatched, ReposiliteSidecarClient.DeployOutcome outcome) {
    }

    /**
     * Deploys one Maven asset to the Reposilite sidecar, but only if {@code versionFenceSnapshot}
     * still matches this exact version's current fence, checked and acted on inside the very same
     * {@code synchronized} call {@link #deletePackageVersions}, {@link #deletePackage}, {@link
     * #deleteRepository}, and {@link #disposePackageVersions} already hold for their own entire
     * operation, so the two can never interleave at all: whichever gets here first finishes its
     * entire write (or delete) before the other even starts, so a delete or disposal either
     * already bumped the fence before this check runs (caught right here, nothing written) or
     * has not started yet (and will see this exact write as part of what it must clean up, once
     * this call returns and releases the lock). A plain compare-the-fence-before-and-after-the-write
     * check, without the shared lock, could only narrow that window, never close it, and a
     * rollback compensating for whatever landed in the narrower window would still risk deleting
     * a different, later attempt's own legitimate write if it matched by name alone.
     *
     * <p>Byte accounting runs inside this exact same locked call, right after a real write,
     * rather than in a separate call made after this one already returned and released the lock:
     * {@link #recordContainerBackedAssetBytes} (itself {@code synchronized}, safely reentrant
     * from here on the same thread) could otherwise be straddled by a delete or disposal landing
     * in the gap between this call releasing the lock and that separate call acquiring it,
     * subtracting this asset's bytes as part of its own normal cleanup before the separate call
     * added them, leaving {@code DescribeDomain.assetSizeBytes} permanently over-counted for an
     * asset already gone.
     *
     * <p>{@code reposilite}, {@code repoId}, {@code gav}, and {@code content} come from the
     * caller, not a field here, so this service never needs its own reference to a sidecar
     * client: the real, slow fetch from the public source that produced {@code content} must
     * already be finished before calling this, since it must never itself run while this lock is
     * held, the same way every other synchronized method here only ever talks to a sidecar it
     * already has everything it needs for.
     *
     * <p>The fence comparison alone only proves nothing changed <em>since the caller's own
     * snapshot was taken</em>; it says nothing about whether this version was already Disposed or
     * Archived <em>before</em> that snapshot, the one case a plain delete/recreate (a fresh,
     * legitimate fence value with no override at all) can never produce. A request the
     * controller's own {@code isDownloadable} check already let through before a disposal that
     * landed before this attempt's own snapshot was even taken, delayed past it by the real fetch
     * above, would otherwise still write real bytes back for a version whose status says it can
     * no longer be used. The status is checked here directly, inside the same lock {@link
     * #disposePackageVersions} itself holds while writing that exact status, so the two can no
     * longer straddle each other either.
     *
     * <p>{@code episodeId} must be the exact one {@link #claimMavenRetainedVersionOrigin} returned
     * for this write's own claim, checked here against whatever episode (if any) currently owns
     * the version's origin. Neither fence catches a {@link #deletePackage} that found no real
     * content yet to delete: it removes the origin claim outright but, having deleted nothing,
     * never bumps the package fence either, so a sibling attempt still mid-fetch under the old,
     * now-removed claim would otherwise see both fences still match and write its content back
     * under whatever connection claimed the version next, mixing assets from two different public
     * sources into one version. Checking the live claim's own episode identity, not just the
     * fences, catches exactly that case: a torn-down-and-replaced claim can never share an episode
     * with the attempt that held the old one, no matter how its connection name compares.
     */
    public synchronized MavenDeployAttemptResult deployMavenAssetUnderVersionFence(String region, String domain,
            String domainOwner, String repository, String namespace, String packageName, String version,
            long versionFenceSnapshot, long packageFenceSnapshot, long episodeId, ReposiliteSidecarClient reposilite,
            String repoId, String gav, byte[] content) {
        if (!retentionWriteStillAllowed(region, domain, domainOwner, repository, "maven", namespace, packageName,
                version, repoId, versionFenceSnapshot, episodeId)) {
            return new MavenDeployAttemptResult(false, null);
        }
        ReposiliteSidecarClient.DeployOutcome outcome;
        try {
            outcome = reposilite.deployArtifact(repoId, gav, content);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not deploy {0} while retaining a Maven release through an external connection.",
                    gav);
            return new MavenDeployAttemptResult(true, null);
        }
        if ((outcome.status() == 200 || outcome.status() == 201) && outcome.wroteNewContent()) {
            recordContainerBackedAssetBytes(region, domain, domainOwner, repository, "maven", namespace,
                    packageName, content.length, packageFenceSnapshot);
        }
        return new MavenDeployAttemptResult(true, outcome);
    }

    /**
     * {@link #deployMavenAssetUnderVersionFence(String, String, String, String, String, String,
     * String, long, long, long, ReposiliteSidecarClient, String, String, byte[])}'s own streamed
     * sibling, for a release too large to ever hold as one {@code byte[]} (Maven's real-world
     * assets are the least likely of any format here to actually need this, but the mechanism is
     * shared infrastructure, not a per-format one): {@code contentLength} is the caller's own
     * already-known size (from staging/digesting the upload), passed through rather than re-read
     * from disk a second time.
     */
    public synchronized MavenDeployAttemptResult deployMavenAssetUnderVersionFence(String region, String domain,
            String domainOwner, String repository, String namespace, String packageName, String version,
            long versionFenceSnapshot, long packageFenceSnapshot, long episodeId, ReposiliteSidecarClient reposilite,
            String repoId, String gav, Path content, long contentLength) {
        if (!retentionWriteStillAllowed(region, domain, domainOwner, repository, "maven", namespace, packageName,
                version, repoId, versionFenceSnapshot, episodeId)) {
            return new MavenDeployAttemptResult(false, null);
        }
        ReposiliteSidecarClient.DeployOutcome outcome;
        try {
            outcome = reposilite.deployArtifact(repoId, gav, content);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not deploy {0} while retaining a Maven release through an external connection.",
                    gav);
            return new MavenDeployAttemptResult(true, null);
        }
        if ((outcome.status() == 200 || outcome.status() == 201) && outcome.wroteNewContent()) {
            recordContainerBackedAssetBytes(region, domain, domainOwner, repository, "maven", namespace,
                    packageName, contentLength, packageFenceSnapshot);
        }
        return new MavenDeployAttemptResult(true, outcome);
    }

    /**
     * The shared fence/status/claim-episode gate {@link #deployMavenAssetUnderVersionFence} and
     * {@link #retainAssetUnderVersionFence} both check, inside the very same {@code synchronized}
     * call, right before their own format-specific sidecar write: see {@link
     * #deployMavenAssetUnderVersionFence}'s own javadoc for the full race this closes against
     * {@code deletePackageVersions}/{@code deletePackage}/{@code deleteRepository}/{@code
     * disposePackageVersions}, all still held under this exact same lock. Not {@code
     * synchronized} itself: only ever called from inside a caller that already is, on this same
     * instance, so re-entering the (reentrant) monitor here would add nothing.
     */
    private boolean retentionWriteStillAllowed(String region, String domain, String domainOwner, String repository,
            String format, String namespace, String packageName, String version, String repoId,
            long versionFenceSnapshot, long episodeId) {
        String owner = effectiveOwner(domainOwner);
        // Not a nuget-specific quirk: needed by any format whose sidecar client holds a real
        // per-request container lease (beginUse/endUse actually doing something, not the no-op
        // default) that could go stale if the repository is deleted and recreated mid-write.
        // KellnrSidecarClient (cargo) delegates beginUse/endUse to a real lease exactly like
        // BagetterSidecarClient (nuget) does, so it has the identical exposure.
        if ("nuget".equals(format) || "cargo".equals(format)) {
            if (!isCurrentRepositorySidecar(owner, region, domain, repository, format, repoId)) {
                return false;
            }
        }
        if (currentContainerBackedVersionFence(region, domain, domainOwner, repository, format, namespace,
                packageName, version) != versionFenceSnapshot) {
            return false;
        }
        String status = currentContainerBackedVersionStatus(owner, region, domain, repository, format, namespace,
                packageName, version, repoId).status();
        if ("Disposed".equals(status) || "Archived".equals(status)) {
            return false;
        }
        String claimKey = ownerScopedKey(owner, packageVersionKey(region, domain, repository, format, namespace,
                accountingPackageName(format, packageName), normalizedContainerBackedVersion(format, version)));
        RetainedVersionOriginClaim currentClaim = retainedVersionOriginConnections.get(claimKey);
        return currentClaim != null && currentClaim.episodeId() == episodeId;
    }

    /**
     * The outcome of {@link #retainAssetUnderVersionFence}: {@code fenceMatched} is {@code false}
     * only when the version's fence (or status, or claim episode) no longer allowed the write at
     * all, in which case {@code wroteNewContent} is always {@code false}; otherwise {@code
     * wroteNewContent} is {@code true} once the sidecar write itself genuinely succeeded.
     */
    public record AssetRetentionAttemptResult(boolean fenceMatched, boolean wroteNewContent) {
    }

    /**
     * Generic sibling of {@link #deployMavenAssetUnderVersionFence}, for npm/pypi/nuget's own
     * external-connection importers to write a retained asset into their own sidecar under the
     * same fence/status/claim-episode protection Maven's own method already provides, inside the
     * exact same lock {@code deletePackageVersions}/{@code deletePackage}/{@code
     * deleteRepository}/{@code disposePackageVersions} hold for their own entire operation.
     *
     * <p>{@code write} is the caller's own sidecar call, run only once the fence actually still
     * allows it, inside this same {@code synchronized} method: a plain {@link Runnable} rather
     * than a fixed {@code RepositorySidecarManager}/{@code storePackageVersionAsset} shape (found
     * by Greptile's review of npm's own external-connection work) since npm's own write needs to
     * reuse the real registry's own version document to avoid dropping {@code dependencies}/
     * {@code engines}/{@code scripts}, something {@link RepositorySidecarManager#storePackageVersionAsset}'s
     * fixed signature has no way to carry through; nuget's own call wraps the exact same plain
     * {@code storePackageVersionAsset} call this method used to make itself. Reports no status
     * code or idempotent-match distinction of its own: it either succeeds or throws. A caller
     * that wants to avoid double-counting bytes on a retry should check {@link
     * RepositorySidecarManager#fetchPackageVersionAsset} first and skip this call entirely when
     * the asset is already there with matching content, the same way a direct upload's own
     * idempotency check already does for this format's controller.
     */
    public synchronized AssetRetentionAttemptResult retainAssetUnderVersionFence(String region, String domain,
            String domainOwner, String repository, String format, String namespace, String packageName,
            String version, long versionFenceSnapshot, long packageFenceSnapshot, long episodeId,
            String repositoryContainerId, String assetName, long contentLength, Runnable write) {
        if (!retentionWriteStillAllowed(region, domain, domainOwner, repository, format, namespace, packageName,
                version, repositoryContainerId, versionFenceSnapshot, episodeId)) {
            return new AssetRetentionAttemptResult(false, false);
        }
        try {
            write.run();
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not write {0} {1} {2}''s asset {3} while retaining it through an external "
                    + "connection.", format, packageName, version, assetName);
            return new AssetRetentionAttemptResult(true, false);
        }
        recordContainerBackedAssetBytes(region, domain, domainOwner, repository, format, namespace, packageName,
                contentLength, packageFenceSnapshot);
        return new AssetRetentionAttemptResult(true, true);
    }

    /**
     * {@link ReposiliteSidecarClient#mergeExternalConnectionReleaseVersions}'s own counterpart to
     * {@link #deployMavenAssetUnderVersionFence}, at package granularity rather than one version's:
     * a metadata merge has no single version or claim episode of its own to check against, since
     * it only ever advertises versions, never retains real bytes for any of them. Checked and
     * acted on inside this very same {@code synchronized} call {@link #deletePackage} already
     * holds for its own entire operation (and bumps {@code containerBackedPackageDeletionFence}
     * behind), so the two can never interleave.
     *
     * <p>Raised by Greptile's review: {@code CodeArtifactMavenExternalConnectionImporter} used to
     * fetch the real public repository's metadata and write the merge straight back with no fence
     * check at all. A {@code DeletePackage} that finished while that real, slow fetch was still in
     * flight would have its removal silently undone the moment the fetch finally completed and
     * this write landed, resurrecting a {@code maven-metadata.xml} (and its checksums) for a
     * package {@code DeletePackage} had already told its caller was gone, even if the external
     * connection itself was also removed somewhere in that same gap.
     *
     * <p>{@code packageFenceSnapshot} is whatever {@link #currentContainerBackedPackageFence}
     * returned when the importer called it, right before issuing the real fetch that produced
     * {@code externalMetadataXml}; {@code reposilite}, {@code repoId}, and the rest of the merge's
     * own inputs come from the caller for the same reason {@link #deployMavenAssetUnderVersionFence}
     * takes them as parameters rather than fields: the slow part already happened before this lock
     * was ever taken.
     *
     * <p>Raised by Greptile's review: the package fence alone says nothing about {@link
     * #deleteRepository} (also {@code synchronized} on this same lock) having removed the whole
     * repository, not just this one package, while that same fetch was in flight. Without also
     * checking that here, {@link ReposiliteSidecarClient#mergeExternalConnectionReleaseVersions}'s
     * own {@code ensureRepository} call would transparently recreate the Reposilite repository
     * {@code deleteRepository} had just torn down, leaving real metadata and checksum files behind
     * with no CodeArtifact repository left through which anything could ever delete them again.
     */
    public synchronized boolean mergeMavenMetadataUnderPackageFence(String region, String domain,
            String domainOwner, String repository, String namespace, String packageName, long packageFenceSnapshot,
            ReposiliteSidecarClient reposilite, String repoId, byte[] externalMetadataXml,
            Predicate<String> versionAllowed, boolean allowSnapshots) {
        if (currentContainerBackedPackageFence(region, domain, domainOwner, repository, "maven", namespace,
                packageName) != packageFenceSnapshot) {
            return false;
        }
        String owner = effectiveOwner(domainOwner);
        if (repositories.getForAccount(owner, repositoryKey(region, domain, repository)).isEmpty()) {
            return false;
        }
        return reposilite.mergeExternalConnectionReleaseVersions(repoId, namespace, packageName, externalMetadataXml,
                versionAllowed, allowSnapshots);
    }

    /**
     * Whether a package has any real version behind it: a stored {@code packageVersions} record
     * for generic, or the repository's own sidecar for a container-backed format. Deliberately
     * does not know about {@code packageOriginConfigs}; {@link #describePackage} checks that
     * separately and short-circuits before ever calling this, so an origin-config-only package
     * (no versions) never pays for a sidecar round trip just to be found.
     */
    private boolean packageExistsViaVersionsOrSidecar(String region, String domain, String owner, String repository,
            String format, String namespace, String packageName) {
        return CONTAINER_BACKED_FORMATS.contains(format)
                ? containerBackedPackageExists(region, domain, owner, repository, format, namespace, packageName)
                : genericPackageExists(region, domain, owner, repository, format, namespace, packageName);
    }

    private boolean containerBackedPackageExists(String region, String domain, String owner, String repository,
            String format, String namespace, String packageName) {
        RepositorySidecarManager manager = sidecarRegistry.forFormat(format).orElse(null);
        if (manager == null) {
            return false;
        }
        String repoId = resolveContainerIdAndBeginUse(format, region, domain, owner, repository, manager);
        try {
            return manager.packageExists(repoId, domain, repository, namespace, packageName);
        } finally {
            endSidecarUse(manager, repoId);
        }
    }

    private boolean genericPackageExists(String region, String domain, String owner, String repository,
            String format, String namespace, String packageName) {
        return !genericPackageVersions(region, domain, owner, repository, format, namespace, packageName).isEmpty();
    }

    private List<CodeArtifactPackageVersion> genericPackageVersions(String region, String domain, String owner,
            String repository, String format, String namespace, String packageName) {
        String prefix = packageVersionKey(region, domain, repository, format, namespace, packageName, "");
        String wantedNamespace = namespace == null ? "" : namespace;
        return packageVersions.scanForAccount(owner, key -> key.startsWith(prefix)).stream()
                .filter(pv -> format.equals(pv.getFormat())
                        && packageName.equals(pv.getPackageName())
                        && wantedNamespace.equals(pv.getNamespace() == null ? "" : pv.getNamespace()))
                .toList();
    }

    /**
     * Deletes a package and every one of its versions. A deleted package cannot be restored,
     * matching the real API's own documented behavior. Existence is checked where the package
     * actually lives, the same way {@link #describePackage} checks it, so a nonexistent package
     * answers {@code ResourceNotFoundException} rather than silently succeeding.
     *
     * <p>{@code synchronized} for the same reason {@link #publishPackageVersion} is: without a
     * shared lock, a publish and a delete racing the same generic package could interleave (a
     * version restored after its asset bytes are already gone, or a version published mid-scan
     * silently surviving or being dropped).
     */
    public synchronized PackageDescription deletePackage(String region, String domain, String domainOwner,
            String repository, String format, String namespace, String packageName) {
        validatePackageCoordinates(format, namespace, packageName, "deleting");
        requireNonBlank(domain, "domain");
        requireNonBlank(repository, "repository");
        String owner = effectiveOwner(domainOwner);
        requireRepository(owner, repositoryKey(region, domain, repository), repository);
        // Looked up before any deletion below: an origin-config-only package (no version ever
        // published, see putPackageOriginConfiguration) is the one case where neither branch below
        // finds anything real to delete, yet the package still exists, the same way describePackage
        // already recognizes it. hadRealContent carries whether the branch actually found something.
        // accountingKey, not the raw packageName: every packageOriginConfigs reader/writer now
        // keys by the same normalized spelling (accountingPackageName's own javadoc), and this one
        // key already serves every other per-package map below too.
        String accountingKey = packageKey(region, domain, repository, format, namespace,
                accountingPackageName(format, packageName));
        Optional<PackageOriginConfig> originConfig = packageOriginConfig(owner, accountingKey, format);
        boolean hadRealContent;
        if (CONTAINER_BACKED_FORMATS.contains(format)) {
            hadRealContent = deleteContainerBackedPackageIfPresent(region, domain, owner, repository, format,
                    namespace, packageName);
            if (hadRealContent || originConfig.isPresent()) {
                // Bumped on any deletion this call actually goes through with, not just one that
                // removed real content: see currentContainerBackedPackageFence's own javadoc for
                // what this protects against, and why it can replace a sidecar round trip entirely
                // rather than just relocate one. Raised by Greptile's review: an origin-config-only
                // package (no real content, just a stored PutPackageOriginConfiguration) used to
                // leave this fence untouched, so a Maven metadata merge already in flight for that
                // exact package, racing this exact delete, could still write maven-metadata.xml
                // back afterward with a snapshot that still matched, resurrecting a package this
                // call had already told its caller was gone.
                containerBackedPackageDeletionFence.put(ownerScopedKey(owner, accountingKey),
                        containerBackedPackageDeletionCounter.incrementAndGet());
            }
            // Harmless to do unconditionally: without this, a package republished under the same
            // namespace/packageName/version after being deleted would inherit the deleted
            // publish's readme text instead of whatever (or nothing) the new publish itself sent.
            // Built from accountingKey: readme capture/lookup key off accountingPackageName the
            // same way the fence and byte accounting just above do (see accountingPackageName's
            // own javadoc), so a pypi package deleted under one case/punctuation spelling still
            // finds the readme captured under another.
            String ownerScopedReadmePrefix = ownerScopedKey(owner, accountingKey) + "::";
            packageVersionReadmes.keySet().stream()
                    .filter(k -> k.startsWith(ownerScopedReadmePrefix))
                    .toList()
                    .forEach(packageVersionReadmes::remove);
            // Same prefix, same reasoning, for updatePackageVersionsStatus/disposePackageVersions'
            // own per-version overrides; the side index is removed outright rather than
            // prefix-scanned since its own key is exactly ownerScopedKey(owner, accountingKey).
            containerBackedPackageVersionStatusOverrides.keySet().stream()
                    .filter(k -> k.startsWith(ownerScopedReadmePrefix))
                    .toList()
                    .forEach(containerBackedPackageVersionStatusOverrides::remove);
            containerBackedOverriddenVersionsByPackage.remove(ownerScopedKey(owner, accountingKey));
            // Same prefix, same reasoning: a package deleted and republished under the
            // same coordinates must not inherit a previous version's claimed retention origin,
            // which would otherwise keep refusing a genuine new retention attempt under
            // whichever connection the repository has configured now.
            retainedVersionOriginConnections.keySet().stream()
                    .filter(k -> k.startsWith(ownerScopedReadmePrefix))
                    .toList()
                    .forEach(retainedVersionOriginConnections::remove);
            if (namespace == null) {
                Set<String> packageNames = containerBackedOverriddenPackagesByRepository.get(
                        ownerScopedKey(owner, repositoryFormatKey(region, domain, repository, format)));
                if (packageNames != null) {
                    packageNames.remove(accountingPackageName(format, packageName));
                }
            }
        } else {
            List<CodeArtifactPackageVersion> versions = genericPackageVersions(region, domain, owner, repository,
                    format, namespace, packageName);
            hadRealContent = !versions.isEmpty();
            for (CodeArtifactPackageVersion pv : versions) {
                String versionKey = packageVersionKey(region, domain, repository, format, namespace, packageName,
                        pv.getVersion());
                // Metadata goes first: once the version record is gone, no caller can reach a
                // deleted asset's bytes through it regardless of whether the cleanup below
                // succeeds. Deleting bytes first and metadata last, if a later asset in the same
                // version failed to delete, would leave a surviving record pointing at bytes
                // already gone.
                packageVersions.deleteForAccount(owner, versionKey);
                for (PackageAsset asset : pv.getAssets().values()) {
                    try {
                        deleteAssetContent(owner, versionKey, asset.getName());
                    } catch (UncheckedIOException e) {
                        LOG.warnv(e, "Could not delete CodeArtifact asset file for {0}/{1}: {2}", versionKey,
                                asset.getName(), e.getMessage());
                    }
                }
                // Same reasoning as the container-backed branch's own cleanup just above: a
                // generic package deleted and republished under the same coordinates must not
                // inherit a previous version's CopyPackageVersions(includeFromUpstream) claim.
                retainedVersionOriginConnections.remove(ownerScopedKey(owner, versionKey));
            }
        }
        if (!hadRealContent && originConfig.isEmpty()) {
            throw notFound("Package '" + packageName + "' was not found.", packageName, "package");
        }
        // DeletePackage removes the package entity itself, origin configuration included (AWS's
        // own doc: "Deletes a package and all associated package versions"), and the real
        // DeletePackage response's deletedPackage.originConfiguration reports whatever restrictions
        // were actually in effect, not CodeArtifact's bare defaults. A later DescribePackage on the
        // same coordinates must 404 rather than finding a zero-version package the deleted config
        // left behind.
        migrateOriginConfigs(owner);
        packageOriginConfigs.deleteForAccount(owner, accountingKey);
        // Harmless no-op for generic (nothing is ever recorded there under this key; its bytes
        // live in packageVersions instead, already gone via the version-deleting branch above).
        // The byte count was written under whichever spelling actually matches what the real
        // sidecar itself treats as this package's identity (accountingPackageName's own javadoc).
        containerBackedAssetBytes.remove(ownerScopedKey(owner, accountingKey));
        String publishRestriction = originConfig.map(PackageOriginConfig::getPublishRestriction).orElse("ALLOW");
        String upstreamRestriction = originConfig.map(PackageOriginConfig::getUpstreamRestriction).orElse("BLOCK");
        return new PackageDescription(format, namespace, packageName, publishRestriction, upstreamRestriction);
    }

    /**
     * Each sidecar's delete capability differs enough that there is no honest shared implementation:
     * Verdaccio and Reposilite remove a whole package in one call, while pypiserver's and BaGetter's
     * own management endpoints only delete one exact name/version pair per call, so {@code
     * PypiserverSidecarClient} and {@code BagetterSidecarClient} each list every file or version first
     * and remove each one in turn; all four are confirmed against live containers.
     * {@link RepositorySidecarManager#deletePackage}'s default still throws
     * {@link UnsupportedOperationException} for a sidecar that genuinely cannot do this, rather than
     * silently leaving the package in place or claiming a success it cannot back up; that becomes a
     * real, if deliberately blunt, AWS error here instead of an unhandled 500.
     *
     * <p>Returns whether the sidecar actually had the package, rather than throwing when it does
     * not: the caller still has to decide between success (an origin-config-only package with
     * nothing real behind it yet) and a genuine 404, which needs the origin-config lookup this
     * method deliberately knows nothing about.
     *
     * <p>Always asks the sidecar, even for a package deletePackage otherwise knows only through a
     * stored origin configuration: unlike describePackage's short-circuit, a package set up this
     * way is a real target for a later native-protocol publish (PublishPackageVersion only ever
     * accepts generic, but {@code mvn deploy}/{@code npm publish}/{@code twine upload} go straight
     * to the sidecar and leave no record here), so skipping this call could silently leave real
     * content behind. The cost is a lazily-started container on every container-backed delete,
     * origin-config-only or not; that cost already existed for every real package before this
     * method's origin-config awareness, this just stops it from being skipped by accident instead
     * of by choice.
     *
     * <p>Checked through {@link RepositorySidecarManager#hasAnyContentToDelete}, not {@link
     * RepositorySidecarManager#packageExists}: a Maven package that only ever had its {@code
     * maven-metadata.xml} merged in from an external connection, with no version ever actually
     * retained, correctly answers {@code packageExists} {@code false} (see that method's own
     * javadoc), but still has that merged metadata file sitting on the sidecar for this call to
     * actually remove, rather than skipping the delete and reporting success while leaving it
     * fetchable.
     */
    private boolean deleteContainerBackedPackageIfPresent(String region, String domain, String owner,
            String repository, String format, String namespace, String packageName) {
        String repoId = ensureFormatContainerId(format, region, domain, owner, repository);
        RepositorySidecarManager manager = sidecarRegistry.forFormat(format)
                .orElseThrow(() -> notFound("Package '" + packageName + "' was not found.", packageName, "package"));
        if (!manager.hasAnyContentToDelete(repoId, domain, repository, namespace, packageName)) {
            return false;
        }
        try {
            manager.deletePackage(repoId, domain, repository, namespace, packageName);
        } catch (UnsupportedOperationException e) {
            throw new AwsException("InternalServerException",
                    "Deleting a " + format + " package is not yet supported by this emulator.", 500);
        }
        return true;
    }

    private void deleteAssetContent(String owner, String packageVersionKey, String assetName) {
        if (inMemory) {
            memoryAssetStore.remove(assetStoreKey(owner, packageVersionKey, assetName));
            return;
        }
        Path filePath = resolveAssetPath(owner, packageVersionKey, assetName);
        try {
            Files.deleteIfExists(filePath);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to delete CodeArtifact asset file: " + filePath, e);
        }
    }

    public PackageVersionAssetResult getPackageVersionAsset(String region, String domain, String domainOwner,
            String repository, String format, String namespace, String packageName, String version,
            String assetName, String packageVersionRevision) {
        String owner = validateAssetFetchArguments(format, domain, repository, packageName, version, assetName,
                namespace, domainOwner);

        // Maven, npm, pypi, and nuget are metadata-free passthroughs straight to their own sidecar
        // (ReposiliteSidecarClient/VerdaccioSidecarClient/PypiserverSidecarClient/BagetterSidecarClient): publish for
        // these formats never goes through publishPackageVersion (it only ever accepts "generic"),
        // so packageVersions can never hold a record for them. Bridge straight to the sidecar
        // that actually has the asset instead of always 404ing here.
        if (CONTAINER_BACKED_FORMATS.contains(format)) {
            return getContainerBackedPackageVersionAsset(region, domain, owner, repository, format, namespace,
                    packageName, version, assetName, packageVersionRevision);
        }

        String key = packageVersionKey(region, domain, repository, format, namespace, packageName, version);
        CodeArtifactPackageVersion pv = packageVersions.getForAccount(owner, key)
                .orElseThrow(() -> notFound("Package version '" + version + "' of package '" + packageName
                        + "' was not found.", version, "package-version"));
        requireAssetDownloadable(pv.getStatus(), version);
        if (packageVersionRevision != null && !packageVersionRevision.equals(pv.getRevision())) {
            throw notFound("Package version '" + version + "' was not found at revision '"
                    + packageVersionRevision + "'.", version, "package-version");
        }
        PackageAsset asset = pv.getAssets().get(assetName);
        if (asset == null) {
            throw notFound("Asset '" + assetName + "' was not found on package version '" + version + "'.",
                    assetName, "asset");
        }
        // The live object's content may already be populated (same JVM as the publish that set
        // it), but it isn't guaranteed to be: a reload from the persisted store never restores it,
        // since it's excluded from that JSON/WAL. Always re-read from the asset store itself
        // rather than trusting whatever happens to already be on the object.
        asset.setContent(readAssetContent(owner, key, assetName));
        return new PackageVersionAssetResult(asset, pv.getRevision());
    }

    /**
     * {@link #getPackageVersionAsset}'s streamed sibling, for {@code GetPackageVersionAsset}'s real
     * HTTP entry point, which has to hand back whatever was actually published, and that can be
     * gigabytes: the {@code byte[]}-returning method above stays exactly as it was for its ~40
     * direct test call sites and anything else that only ever fetches a small fixture. The caller
     * owns closing the returned stream.
     */
    public PackageVersionAssetStreamResult getPackageVersionAssetStreamed(String region, String domain,
            String domainOwner, String repository, String format, String namespace, String packageName,
            String version, String assetName, String packageVersionRevision) {
        String owner = validateAssetFetchArguments(format, domain, repository, packageName, version, assetName,
                namespace, domainOwner);

        if (CONTAINER_BACKED_FORMATS.contains(format)) {
            return getContainerBackedPackageVersionAssetStreamed(region, domain, owner, repository, format,
                    namespace, packageName, version, assetName, packageVersionRevision);
        }

        String key = packageVersionKey(region, domain, repository, format, namespace, packageName, version);
        CodeArtifactPackageVersion pv = packageVersions.getForAccount(owner, key)
                .orElseThrow(() -> notFound("Package version '" + version + "' of package '" + packageName
                        + "' was not found.", version, "package-version"));
        requireAssetDownloadable(pv.getStatus(), version);
        if (packageVersionRevision != null && !packageVersionRevision.equals(pv.getRevision())) {
            throw notFound("Package version '" + version + "' was not found at revision '"
                    + packageVersionRevision + "'.", version, "package-version");
        }
        PackageAsset asset = pv.getAssets().get(assetName);
        if (asset == null) {
            throw notFound("Asset '" + assetName + "' was not found on package version '" + version + "'.",
                    assetName, "asset");
        }
        return new PackageVersionAssetStreamResult(openAssetContent(owner, key, assetName), asset.getSize(),
                assetName, pv.getRevision());
    }

    private String validateAssetFetchArguments(String format, String domain, String repository, String packageName,
            String version, String assetName, String namespace, String domainOwner) {
        if (format == null || !PACKAGE_FORMATS.contains(format)) {
            throw validation("format must be one of " + PACKAGE_FORMATS + ".");
        }
        requireNonBlank(domain, "domain");
        requireNonBlank(repository, "repository");
        requireNonBlank(packageName, "package");
        requireNonBlank(version, "packageVersion");
        requireNonBlank(assetName, "asset");
        validatePackageToken("package", packageName);
        validatePackageToken("packageVersion", version);
        if (namespace != null) {
            validatePackageToken("namespace", namespace);
        }
        return effectiveOwner(domainOwner);
    }

    private PackageVersionAssetResult getContainerBackedPackageVersionAsset(String region, String domain,
            String owner, String repository, String format, String namespace, String packageName, String version,
            String assetName, String packageVersionRevision) {
        if ("maven".equals(format) && (namespace == null || namespace.isBlank())) {
            throw validation("namespace is required when requesting an asset from a maven package version.");
        }
        RepositorySidecarManager manager = sidecarRegistry.forFormat(format)
                .orElseThrow(() -> notFound("Package version '" + version + "' of package '" + packageName
                        + "' was not found.", version, "package-version"));
        String repoId = resolveContainerIdAndBeginUse(format, region, domain, owner, repository, manager);
        try {
            // No separate existence check needed here the way describeContainerBackedPackageVersion
            // needs one: fetchPackageVersionAsset's own empty result already 404s a version that never
            // existed at all (see below), and requireAssetDownloadable below already blocks a version
            // this emulator knows is Archived/Disposed purely from the override map, with no sidecar
            // round trip required to tell the two cases apart.
            PackageVersionStatusOverride state = currentContainerBackedVersionStatus(owner, region, domain, repository,
                    format, namespace, packageName, version, repoId);
            String revision = state.revision();
            if (packageVersionRevision != null && !packageVersionRevision.equals(revision)) {
                throw notFound("Package version '" + version + "' was not found at revision '"
                        + packageVersionRevision + "'.", version, "package-version");
            }
            requireAssetDownloadable(state.status(), version);
            byte[] content = manager.fetchPackageVersionAsset(repoId, domain, repository, namespace, packageName,
                            version, assetName)
                    .orElseThrow(() -> notFound("Asset '" + assetName + "' was not found on package version '"
                            + version + "'.", assetName, "asset"));
            PackageAsset asset = new PackageAsset();
            asset.setName(assetName);
            asset.setSize(content.length);
            asset.setContent(content);
            asset.setHashes(computeHashes(content));
            return new PackageVersionAssetResult(asset, revision);
        } finally {
            endSidecarUse(manager, repoId);
        }
    }

    /** {@link #getContainerBackedPackageVersionAsset}'s streamed sibling; see that method's own javadoc. */
    private PackageVersionAssetStreamResult getContainerBackedPackageVersionAssetStreamed(String region,
            String domain, String owner, String repository, String format, String namespace, String packageName,
            String version, String assetName, String packageVersionRevision) {
        if ("maven".equals(format) && (namespace == null || namespace.isBlank())) {
            throw validation("namespace is required when requesting an asset from a maven package version.");
        }
        RepositorySidecarManager manager = sidecarRegistry.forFormat(format)
                .orElseThrow(() -> notFound("Package version '" + version + "' of package '" + packageName
                        + "' was not found.", version, "package-version"));
        String repoId = resolveContainerIdAndBeginUse(format, region, domain, owner, repository, manager);
        boolean leaseTransferred = false;
        try {
            PackageVersionStatusOverride state = currentContainerBackedVersionStatus(owner, region, domain, repository,
                    format, namespace, packageName, version, repoId);
            String revision = state.revision();
            if (packageVersionRevision != null && !packageVersionRevision.equals(revision)) {
                throw notFound("Package version '" + version + "' was not found at revision '"
                        + packageVersionRevision + "'.", version, "package-version");
            }
            requireAssetDownloadable(state.status(), version);
            RepositorySidecarManager.StreamedAsset streamed = manager.fetchPackageVersionAssetStreamed(repoId,
                            domain, repository, namespace, packageName, version, assetName)
                    .orElseThrow(() -> notFound("Asset '" + assetName + "' was not found on package version '"
                            + version + "'.", assetName, "asset"));
            // The caller (CodeArtifactController) only drains this stream later, when JAX-RS
            // actually writes the deferred StreamingOutput response body: releasing the lease
            // here, as soon as this method returns, would let a concurrent DeleteRepository stop
            // this sidecar container mid-download. Tying the release to the stream's own close
            // instead keeps the container alive for exactly as long as beginUse/endUse promise.
            InputStream content = StreamingResponses.closingWith(streamed.content(),
                    () -> endSidecarUse(manager, repoId));
            leaseTransferred = true;
            return new PackageVersionAssetStreamResult(content, streamed.contentLength(), assetName, revision);
        } finally {
            if (!leaseTransferred) {
                endSidecarUse(manager, repoId);
            }
        }
    }

    /**
     * There's no stored revision for a sidecar-backed format to compare against, so one is
     * synthesized from the version coordinate itself (this repository's own sidecar container id,
     * plus namespace/package/version), not the fetched asset's own bytes: a real revision is
     * shared by every asset of one package version (a Maven version's JAR and POM alike), so
     * hashing per-asset content would give a client that described the version once, then tried
     * to fetch a second asset at that same revision, a spurious not-found on the second call even
     * though both assets genuinely exist. Keying on the sidecar container id, not just the bare
     * namespace/package/version strings, keeps two different repositories (even two with the
     * identical coordinates) from ever synthesizing the same revision.
     *
     * <p>Shared by {@link #getContainerBackedPackageVersionAsset}, {@link
     * #describeContainerBackedPackageVersion}, and {@link #getPackageVersionReadme}'s npm/pypi/nuget
     * answers, so a client calling any two of them for the same version coordinate always sees one
     * consistent revision rather than independently-computed stand-ins that happen to differ.
     * Doesn't change when a new asset is published to the version afterward, unlike a real stored
     * revision would: nothing before this helper existed ever let a client obtain a revision for
     * these formats in the first place (not even a stale one), so this isn't a regression against
     * any previously working staleness check.
     *
     * <p>Truncated to {@link #MAX_REVISION_LENGTH} (50) hex characters of the full SHA-256 digest,
     * not the full 64: {@code CopyPackageVersions}' own {@code versionRevisions} value is
     * wire-model-capped at 50 characters, so a revision this helper hands out through {@code
     * DescribePackageVersion}/{@code GetPackageVersionAsset} must itself fit back into that field
     * or a caller could never round-trip it through a revision-pinned copy. 50 hex characters
     * (200 bits) is still astronomically collision-resistant for distinguishing the handful of
     * live repository/namespace/package/version coordinates this emulator ever holds at once.
     *
     * <p>{@code nuget} normalizes {@code version} first ({@link NuGetVersions#normalize}, the
     * same normalization {@link BagetterSidecarClient}'s own version matching already applies
     * before comparing a requested version against what BaGetter holds): without it, two
     * equivalent spellings of the same NuGet version (AWS's own worked example, {@code 1.00} and
     * {@code 1.0.0}) resolved to the identical stored version but hashed to two different
     * revisions, so a revision obtained with one spelling never matched a later request using the
     * other. Maven, npm, and pypi need no such normalization: only BaGetter's client normalizes
     * the requested version before matching it; Reposilite and Verdaccio match the literal string.
     */
    private static String synthesizeContainerBackedRevision(String format, String repoId, String namespace,
            String packageName, String version) {
        String revisionVersion = "nuget".equals(format) ? NuGetVersions.normalize(version) : version;
        String revisionKey = repoId + "/" + (namespace == null ? "" : namespace) + "/" + packageName + "/"
                + revisionVersion;
        return Digests.sha256Hex(revisionKey.getBytes(StandardCharsets.UTF_8)).substring(0, MAX_REVISION_LENGTH);
    }

    /**
     * Copies one or more versions of a package from one repository to another in the same
     * domain, for every format CodeArtifact supports: {@code generic} through its own {@code
     * packageVersions} store, and {@code maven}/{@code npm}/{@code pypi}/{@code nuget} bridged to
     * their own sidecar (see {@link #copyContainerBackedPackageVersions}). Matches real AWS,
     * which does not restrict this action's {@code format} the way it restricts {@link
     * #publishPackageVersion}'s to {@code generic} alone (confirmed against the wire model:
     * {@code CopyPackageVersionsRequest.format}'s own doc carries no such restriction): every
     * container-backed format publishes straight to its own sidecar and keeps no {@code
     * packageVersions} record this could otherwise read from or write to, so each needed the
     * same per-sidecar fetch-then-republish shape {@code GetPackageVersionAsset}'s own bridge
     * already uses, built on each sidecar's own real wire protocol and confirmed live against a
     * real container for every one of the four: {@code ReposiliteSidecarClient} reuses the write
     * path {@link CodeArtifactMavenController}'s own {@code mvn deploy} passthrough already
     * proved; {@code VerdaccioSidecarClient}, {@code PypiserverSidecarClient}, and {@code
     * BagetterSidecarClient} each speak the real {@code npm publish}/{@code twine upload}/{@code
     * nuget push} wire shape directly, the same one their own data-plane proxies already forward
     * unmodified for a native client.
     *
     * <p>Confirmed against the CodeArtifact User Guide's own worked examples ("Copy package
     * versions"), not assumed from the shared {@code PackageVersionError} error-code enum alone,
     * since that enum is reused across several batch actions and not every code it lists applies
     * to this one:
     * <ul>
     * <li>Exactly one of {@code versions}/{@code versionRevisions} must be given.
     * <li>A requested version absent from the source repository fails {@code NOT_FOUND}.
     * <li>A {@code versionRevisions} entry whose expected revision doesn't match the source's
     * actual one fails {@code MISMATCHED_REVISION}.
     * <li>A version already present in the destination, byte- and metadata-identical to the
     * source, is treated as an already-successful no-op: not copied, and not listed in either
     * response map at all.
     * <li>A version already present in the destination with different content fails {@code
     * ALREADY_EXISTS} unless {@code allowOverwrite} is set, in which case the destination's
     * asset set is replaced outright with the source's.
     * <li>The whole call is all-or-nothing: one requested version failing any of the above
     * aborts every other version that would otherwise have copied cleanly, each reported {@code
     * SKIPPED} rather than performing a partial copy.
     * </ul>
     * {@code NOT_ALLOWED}, {@code MISMATCHED_STATUS}, and the top-level {@code ConflictException}
     * are all part of this action's documented error surface but have no documented trigger
     * specific to {@code CopyPackageVersions} (unlike, say, {@code UpdatePackageVersionsStatus}'s
     * own {@code expectedStatus} parameter, which {@code CopyPackageVersionsRequest} has no
     * equivalent of, or {@code PublishPackageVersion}'s origin-configuration check, which the User
     * Guide's own definition of the "Publish" origin control scopes to direct publish "using
     * package managers or similar tools", a mechanism {@code CopyPackageVersions} is not), this
     * never produces any of the three, rather than guessing at a condition AWS never actually
     * documents for this action.
     *
     * <p>{@code includeFromUpstream} (real AWS flag, default {@code false}): on a miss against
     * the literal {@code sourceRepository}, searches its {@code upstreams} chain (see {@link
     * #resolveUpstreamSearchOrder}) for the first repository with a usable (not Archived, not
     * Disposed) copy of the version and copies from there instead, for every format. Deliberately
     * does not consult {@code isUpstreamRetentionBlocked}/{@code INTERNAL_UPSTREAM} at all, the
     * same "distinct, explicit API action reached through neither mechanism" reasoning this
     * method's own javadoc already gives for skipping origin-configuration entirely: that
     * restriction is documented as gating retention "when requested by a package manager," which
     * this explicit administrative action is not. A version found directly at {@code
     * sourceRepository} records no new claim; one resolved from the upstream chain records the
     * real (possibly several hops deep) source via the same widened claim mechanism the
     * native-protocol importers use (see {@code RetentionOriginKind}).
     *
     * <p>For {@code generic}, a freshly copied version gets a new revision of its own ({@link
     * #newRevision()}, never the source's): the User Guide's own definition of "package version
     * revision" is explicit that "each time a package version is updated, a new package version
     * revision is created," and landing a version in a repository it previously had no record in
     * is such an update at the destination, the same reason {@link #publishPackageVersion}
     * always mints its own rather than ever accepting a caller-supplied one. An identical-content
     * no-op (see above) is correctly the opposite case: nothing was updated at the destination, so
     * its existing revision, whatever it already was, is left untouched. {@code maven}'s
     * destination revision is instead {@link #synthesizeContainerBackedRevision}'s own stable,
     * coordinate-derived value, the same one {@link #describeContainerBackedPackageVersion} and
     * {@link #getContainerBackedPackageVersionAsset} already return for it: there is no
     * "revision changes on update" concept for a container-backed format at all, an existing,
     * documented simplification this does not invent a new exception to.
     *
     * <p>{@code synchronized} for the same reason every other package-mutating method here is: a
     * concurrent publish or delete on either repository must never interleave with this method's
     * own read-then-write of the destination's {@code packageVersions} record, or, for {@code
     * maven}, its sidecar's own backing storage.
     */
    public synchronized CopyPackageVersionsResult copyPackageVersions(String region, String domain,
            String domainOwner, String sourceRepository, String destinationRepository, String format,
            String namespace, String packageName, List<String> versions, Map<String, String> versionRevisions,
            boolean allowOverwrite, boolean includeFromUpstream) {
        if (!"generic".equals(format) && !CONTAINER_BACKED_FORMATS.contains(format)) {
            throw validation("format must be 'generic', 'maven', 'npm', 'pypi', 'nuget', or 'cargo'.");
        }
        boolean hasVersions = versions != null && !versions.isEmpty();
        boolean hasRevisions = versionRevisions != null && !versionRevisions.isEmpty();
        if (hasVersions == hasRevisions) {
            throw validation("Exactly one of versions or versionRevisions must be specified.");
        }
        // AWS's own wire model caps the versions array itself (and, by the same limit applied to
        // the alternate way of naming the same set, versionRevisions) at 100 members; checked
        // against the raw caller-supplied count, before any deduplication below, so a request
        // that only looks small after collapsing repeats still gets rejected.
        int rawRequestedCount = hasVersions ? versions.size() : versionRevisions.size();
        if (rawRequestedCount > MAX_PACKAGE_VERSIONS_PER_BATCH_CALL) {
            throw validation("A single CopyPackageVersions call can copy at most " + MAX_PACKAGE_VERSIONS_PER_BATCH_CALL
                    + " versions.");
        }
        // A duplicate requested version (whether from a caller-supplied repeat in versions, or
        // simply because a Set was never guaranteed here) must not be processed twice: besides
        // the wasted work, double-copying would also waste the per-call quota check below.
        List<String> requestedVersions = List.copyOf(
                new LinkedHashSet<>(hasVersions ? versions : versionRevisions.keySet()));
        validatePackageCoordinates(format, namespace, packageName, "copying");
        for (String requestedVersion : requestedVersions) {
            validatePackageToken("packageVersion", requestedVersion);
            // AWS's own wire model: versionRevisions' map value has "Length Constraints: Minimum
            // length of 1. Maximum length of 50" and "Value Pattern: \S+". A value outside that
            // shape is a malformed request, not a per-version MISMATCHED_REVISION outcome the
            // batch should otherwise report.
            if (hasRevisions) {
                String expectedRevision = versionRevisions.get(requestedVersion);
                if (expectedRevision == null || expectedRevision.length() > MAX_REVISION_LENGTH
                        || !VERSION_REVISION_VALUE.matcher(expectedRevision).matches()) {
                    throw validation("versionRevisions['" + requestedVersion + "'] must be 1-" + MAX_REVISION_LENGTH
                            + " characters with no whitespace.");
                }
            }
        }
        requireNonBlank(domain, "domain");
        String owner = effectiveOwner(domainOwner);
        requireRepository(owner, repositoryKey(region, domain, sourceRepository), sourceRepository);
        requireRepository(owner, repositoryKey(region, domain, destinationRepository), destinationRepository);
        // Deliberately does NOT check the destination package's origin configuration (see
        // putPackageOriginConfiguration): the User Guide's own definition of the "Publish" origin
        // control scopes it exactly to "publish directly to the repository using package managers
        // or similar tools," and "Upstream" to ingestion from an external connection or a
        // configured upstream repository. CopyPackageVersions is a distinct, explicit API action
        // reached through neither mechanism, and nothing in the User Guide's "Editing package
        // origin controls" chapter or the API reference ties the two together. ConflictException
        // is part of this action's documented error list (so it's a real possible response), but
        // this codebase has no confirmed trigger for it on this action and does not guess one.

        if (CONTAINER_BACKED_FORMATS.contains(format)) {
            return copyContainerBackedPackageVersions(region, domain, owner, sourceRepository,
                    destinationRepository, format, namespace, packageName, requestedVersions, versionRevisions,
                    hasRevisions, allowOverwrite, includeFromUpstream);
        }

        Map<String, PackageVersionError> failures = new LinkedHashMap<>();
        List<String> pendingCopies = new ArrayList<>();
        Map<String, CodeArtifactPackageVersion> sourceByVersion = new LinkedHashMap<>();
        // Only ever populated for a version actually resolved from the upstream chain below (not
        // the literal sourceRepository): a direct copy from sourceRepository itself records no
        // claim at all, exactly as before this emulator had any upstream-repository mechanism.
        Map<String, String> resolvedUpstreamSourceByVersion = new LinkedHashMap<>();
        for (String version : requestedVersions) {
            String sourceKey = packageVersionKey(region, domain, sourceRepository, format, namespace, packageName,
                    version);
            CodeArtifactPackageVersion sourcePv = packageVersions.getForAccount(owner, sourceKey).orElse(null);
            // includeFromUpstream (real AWS flag, confirmed cross-format, default false): only
            // consulted on a miss against the literal sourceRepository, matching AWS's own
            // documented CopyPackageVersions behavior ("by default, only copies package versions
            // that are stored in the target repository"). Archived is excluded here too, stricter
            // than the direct-source check just below (which only excludes Disposed): a version
            // this emulator would never resolve against an upstream through any other mechanism
            // should not be silently resurrected into a fresh destination copy just because this
            // one explicit, administrative action went looking further than a direct copy would.
            if (sourcePv == null && includeFromUpstream) {
                for (String candidate : resolveUpstreamSearchOrder(region, domain, owner, sourceRepository)) {
                    String candidateKey = packageVersionKey(region, domain, candidate, format, namespace,
                            packageName, version);
                    CodeArtifactPackageVersion candidatePv = packageVersions.getForAccount(owner, candidateKey)
                            .orElse(null);
                    if (candidatePv != null && !"Disposed".equals(candidatePv.getStatus())
                            && !"Archived".equals(candidatePv.getStatus())) {
                        sourcePv = candidatePv;
                        resolvedUpstreamSourceByVersion.put(version, candidate);
                        break;
                    }
                }
            }
            if (sourcePv == null) {
                failures.put(version, new PackageVersionError("NOT_FOUND", "Could not find version "
                        + version));
                continue;
            }
            // Raised by Greptile's review: disposePackageVersions clears a generic version's
            // assets but keeps its record around (so DescribePackageVersion keeps answering, the
            // same reason the Disposed-destination check below exists), so a disposed source still
            // passes the null check above with an empty asset map. Copying it, with
            // allowOverwrite=true against a healthy destination, would otherwise overwrite that
            // destination's real content and status with the disposed source's empty one while
            // reporting success. Checked before the revision/content comparisons below, the same
            // order checkStatusTransitionAllowed already checks Disposed in.
            if ("Disposed".equals(sourcePv.getStatus())) {
                failures.put(version, new PackageVersionError("NOT_ALLOWED", "Package version " + version
                        + " has already been disposed at the source and cannot be copied"));
                continue;
            }
            if (hasRevisions) {
                String expectedRevision = versionRevisions.get(version);
                if (!sourcePv.getRevision().equals(expectedRevision)) {
                    failures.put(version, new PackageVersionError("MISMATCHED_REVISION",
                            "current revision: " + sourcePv.getRevision() + ", expected revision: "
                                    + expectedRevision));
                    continue;
                }
            }
            String destKey = packageVersionKey(region, domain, destinationRepository, format, namespace,
                    packageName, version);
            CodeArtifactPackageVersion destPv = packageVersions.getForAccount(owner, destKey).orElse(null);
            if (destPv != null) {
                // Raised by hectorvent's review, matching copyContainerBackedPackageVersions's own
                // Disposed-destination guard: applyGenericStatusChange clears a disposed version's
                // assets but keeps its record around (so DescribePackageVersion keeps answering),
                // which means packageVersionContentMatches below can never see a match against an
                // emptied asset map, and without this check the plain-overwrite branch would
                // resurrect a destination the User Guide says "can no longer be used."
                if ("Disposed".equals(destPv.getStatus())) {
                    failures.put(version, new PackageVersionError("NOT_ALLOWED", "Package version " + version
                            + " has already been disposed at the destination and cannot be republished"));
                    continue;
                }
                if (packageVersionContentMatches(sourcePv, destPv)) {
                    // Identical in both repositories already: AWS's own documented behavior is to
                    // treat this as an already-successful no-op, not copied and not listed in
                    // either response map at all, so this requested version is simply dropped
                    // here rather than added to either failures or pendingCopies.
                    continue;
                }
                if (!allowOverwrite) {
                    failures.put(version, new PackageVersionError("ALREADY_EXISTS",
                            "Version " + version + " already exists"));
                    continue;
                }
            }
            sourceByVersion.put(version, sourcePv);
            pendingCopies.add(version);
        }

        if (!failures.isEmpty()) {
            for (String version : pendingCopies) {
                failures.put(version, new PackageVersionError("SKIPPED", "Version " + version
                        + " was skipped"));
            }
            return new CopyPackageVersionsResult(Map.of(), failures);
        }

        // Every pending version's source assets are read and verified against their persisted
        // hashes before any version in this same batch has anything written to the destination
        // or committed: a missing or corrupted source asset for version 3 of 5 must never leave
        // versions 1 and 2 committed while the batch as a whole fails, and must never be
        // discovered only after this method already started mutating the destination. Each
        // asset is staged to its own temp file rather than held as a byte[] (a whole batch's
        // worth of multi-GB assets could never fit as resident arrays at once); every staged
        // file across the whole batch call is collected here and deleted exactly once in the
        // finally below, regardless of how the batch finishes, the same convention
        // copyContainerBackedPackageVersions already uses.
        List<Path> stagedFiles = new ArrayList<>();
        try {
            Map<String, Map<String, Path>> verifiedContentByVersion = new LinkedHashMap<>();
            for (String version : pendingCopies) {
                verifiedContentByVersion.put(version, verifyAndReadSourceAssets(owner, sourceByVersion.get(version),
                        stagedFiles));
            }

            Map<String, SuccessfulPackageVersionInfo> successes = new LinkedHashMap<>();
            for (String version : pendingCopies) {
                CodeArtifactPackageVersion copied = copyGenericPackageVersionAssets(owner, region, domain,
                        destinationRepository, format, namespace, packageName, version,
                        sourceByVersion.get(version), verifiedContentByVersion.get(version));
                String resolvedUpstreamSource = resolvedUpstreamSourceByVersion.get(version);
                if (resolvedUpstreamSource != null) {
                    recordUpstreamRepositoryOriginForCopiedVersion(region, domain, owner, destinationRepository,
                            format, namespace, packageName, version, resolvedUpstreamSource);
                } else {
                    // A direct copy (resolved straight from the literal sourceRepository, not the
                    // upstream chain) must not leave an earlier CopyPackageVersions(
                    // includeFromUpstream) overwrite's own stale claim behind at this exact
                    // destination coordinate, the same way copyMavenRetainedVersionOriginIfApplicable
                    // already clears its own container-backed equivalent for a plain copy.
                    retainedVersionOriginConnections.remove(ownerScopedKey(owner, packageVersionKey(region, domain,
                            destinationRepository, format, namespace, packageName, version)));
                }
                successes.put(version, new SuccessfulPackageVersionInfo(copied.getRevision(), copied.getStatus()));
            }
            return new CopyPackageVersionsResult(successes, Map.of());
        } finally {
            for (Path staged : stagedFiles) {
                deleteStagedAssetBody(staged);
            }
        }
    }

    /**
     * {@link #copyPackageVersions}'s bridge for a container-backed format: the same NOT_FOUND /
     * MISMATCHED_REVISION / identical-content-no-op / ALREADY_EXISTS / all-or-nothing-SKIPPED
     * semantics as the {@code generic} path, built on the sidecar primitives {@link
     * RepositorySidecarManager#listPackageVersionAssetNames}, {@link
     * RepositorySidecarManager#fetchPackageVersionAsset}, {@link
     * RepositorySidecarManager#storePackageVersionAsset}, and {@link
     * RepositorySidecarManager#deletePackageVersionAsset} instead of the generic path's own {@code
     * packageVersions} store. {@code requestedVersions} and {@code hasRevisions} are the caller's
     * own already-validated, already-deduplicated values, not recomputed here.
     *
     * <p>Every container-backed format's {@link RepositorySidecarManager} overrides all four of
     * these today. A future format whose sidecar manager does not would have its default throw
     * {@link UnsupportedOperationException} from the first one reached, caught here and turned
     * into a real, if deliberately blunt, {@code InternalServerException}: the same convention
     * {@link #deleteContainerBackedPackageIfPresent} already uses for a sidecar capability not
     * yet built, rather than a silent no-op or an unhandled 500.
     *
     * <p>There is no persisted hash to re-verify a container-backed asset's bytes against the way
     * {@link #verifyAndReadSourceAssets} does for generic, so this only confirms an asset {@link
     * RepositorySidecarManager#listPackageVersionAssetNames} just reported is still fetchable
     * immediately afterward, failing the whole batch with {@code InternalServerException} if not
     * (the same storage-integrity failure {@link #verifyAndReadSourceAssets} reports, just without
     * a hash to compare).
     *
     * <p>{@code hasRevisions} can succeed here the same as for {@code generic}: {@link
     * #synthesizeContainerBackedRevision} is truncated to {@link #MAX_REVISION_LENGTH} (50)
     * characters specifically so a revision a caller obtained from {@code
     * DescribePackageVersion}/{@code GetPackageVersionAsset} always fits back into {@code
     * versionRevisions}' own 1-50 character value constraint and compares equal when it is in
     * fact the current one.
     */
    private CopyPackageVersionsResult copyContainerBackedPackageVersions(String region, String domain, String owner,
            String sourceRepository, String destinationRepository, String format, String namespace,
            String packageName, List<String> requestedVersions, Map<String, String> versionRevisions,
            boolean hasRevisions, boolean allowOverwrite, boolean includeFromUpstream) {
        RepositorySidecarManager manager = sidecarRegistry.forFormat(format)
                .orElseThrow(() -> new AwsException("InternalServerException", "Copying a " + format
                        + " package version is not yet supported by this emulator.", 500));
        String sourceRepoId = ensureFormatContainerId(format, region, domain, owner, sourceRepository);
        String destRepoId = ensureFormatContainerId(format, region, domain, owner, destinationRepository);

        Map<String, PackageVersionError> failures = new LinkedHashMap<>();
        List<String> pendingCopies = new ArrayList<>();
        Map<String, List<String>> sourceAssetNamesByVersion = new LinkedHashMap<>();
        Map<String, List<String>> destAssetNamesByVersion = new LinkedHashMap<>();
        // Per-version, since includeFromUpstream lets different requested versions in the same
        // batch resolve from different repositories: defaults to the literal sourceRepository/
        // sourceRepoId for every version, overridden below only for one actually resolved from the
        // upstream chain. resolvedUpstreamSourceByVersion stays unpopulated for a direct hit, the
        // same "no claim recorded for a direct copy" rule the generic branch above applies.
        Map<String, String> effectiveSourceRepositoryByVersion = new LinkedHashMap<>();
        Map<String, String> effectiveSourceRepoIdByVersion = new LinkedHashMap<>();
        Map<String, String> resolvedUpstreamSourceByVersion = new LinkedHashMap<>();
        try {
            for (String version : requestedVersions) {
                String effectiveSourceRepository = sourceRepository;
                String effectiveSourceRepoId = sourceRepoId;
                if (!manager.packageVersionExists(sourceRepoId, domain, sourceRepository, namespace, packageName,
                        version) && includeFromUpstream) {
                    for (String candidate : resolveUpstreamSearchOrder(region, domain, owner, sourceRepository)) {
                        String candidateRepoId = ensureFormatContainerId(format, region, domain, owner, candidate);
                        if (!manager.packageVersionExists(candidateRepoId, domain, candidate, namespace, packageName,
                                version)) {
                            continue;
                        }
                        // Stricter than the direct-source check just below (which only ever
                        // excludes Disposed): matches the generic branch's own reasoning for why
                        // an Archived candidate upstream must not be resolved either.
                        String candidateStatus = currentContainerBackedVersionStatus(owner, region, domain,
                                candidate, format, namespace, packageName, version, candidateRepoId).status();
                        if ("Disposed".equals(candidateStatus) || "Archived".equals(candidateStatus)) {
                            continue;
                        }
                        effectiveSourceRepository = candidate;
                        effectiveSourceRepoId = candidateRepoId;
                        resolvedUpstreamSourceByVersion.put(version, candidate);
                        break;
                    }
                }
                if (!manager.packageVersionExists(effectiveSourceRepoId, domain, effectiveSourceRepository,
                        namespace, packageName, version)) {
                    failures.put(version, new PackageVersionError("NOT_FOUND", "Could not find version "
                            + version));
                    continue;
                }
                // Raised by Greptile's review: a Maven dispose failing partway through its own
                // asset-deletion loop (see deleteContainerBackedVersionAssets's own javadoc)
                // leaves the override reading Disposed while real files genuinely still remain
                // in the version's own directory, so packageVersionExists above alone cannot
                // tell a healthy source apart from a partly-disposed one. Checked against the
                // override directly, the same way the generic path's own source-side guard
                // already does, before this version's real files are ever listed or copied.
                PackageVersionStatusOverride sourceOverride = currentContainerBackedVersionStatus(owner, region,
                        domain, effectiveSourceRepository, format, namespace, packageName, version,
                        effectiveSourceRepoId);
                if ("Disposed".equals(sourceOverride.status())) {
                    failures.put(version, new PackageVersionError("NOT_ALLOWED", "Package version " + version
                            + " has already been disposed at the source and cannot be copied"));
                    continue;
                }
                if (hasRevisions) {
                    String expectedRevision = versionRevisions.get(version);
                    String actualRevision = sourceOverride.revision();
                    if (!actualRevision.equals(expectedRevision)) {
                        failures.put(version, new PackageVersionError("MISMATCHED_REVISION",
                                "current revision: " + actualRevision + ", expected revision: "
                                        + expectedRevision));
                        continue;
                    }
                }
                // Checked regardless of destExists below: disposing a version deletes its real
                // sidecar content, so a disposed destination coordinate almost always has
                // destExists == false by the time anything copies into it again, even though the
                // User Guide is explicit that Disposed "can no longer be used" and can never move
                // to Published (the status this copy's own response would otherwise claim for it).
                PackageVersionStatusOverride destOverride = currentContainerBackedVersionStatus(owner, region,
                        domain, destinationRepository, format, namespace, packageName, version, destRepoId);
                if ("Disposed".equals(destOverride.status())) {
                    failures.put(version, new PackageVersionError("NOT_ALLOWED", "Package version " + version
                            + " has already been disposed at the destination and cannot be republished"));
                    continue;
                }
                List<String> sourceAssetNames = manager.listPackageVersionAssetNames(effectiveSourceRepoId, domain,
                        effectiveSourceRepository, namespace, packageName, version);
                boolean destExists = manager.packageVersionExists(destRepoId, domain, destinationRepository,
                        namespace, packageName, version);
                if (destExists) {
                    List<String> destAssetNames = manager.listPackageVersionAssetNames(destRepoId, domain,
                            destinationRepository, namespace, packageName, version);
                    if (containerBackedVersionContentMatches(manager, effectiveSourceRepoId, effectiveSourceRepository,
                            destRepoId, destinationRepository, domain, namespace, packageName, version,
                            sourceAssetNames, destAssetNames)) {
                        // Identical in both repositories already: the same already-successful,
                        // not-listed-anywhere no-op the generic path applies (see
                        // #copyPackageVersions's own javadoc).
                        continue;
                    }
                    if (!allowOverwrite) {
                        failures.put(version, new PackageVersionError("ALREADY_EXISTS",
                                "Version " + version + " already exists"));
                        continue;
                    }
                    destAssetNamesByVersion.put(version, destAssetNames);
                }
                effectiveSourceRepositoryByVersion.put(version, effectiveSourceRepository);
                effectiveSourceRepoIdByVersion.put(version, effectiveSourceRepoId);
                sourceAssetNamesByVersion.put(version, sourceAssetNames);
                pendingCopies.add(version);
            }
        } catch (UnsupportedOperationException e) {
            throw new AwsException("InternalServerException", "Copying a " + format + " package version is not "
                    + "yet supported by this emulator.", 500);
        }

        if (!failures.isEmpty()) {
            for (String version : pendingCopies) {
                failures.put(version, new PackageVersionError("SKIPPED", "Version " + version
                        + " was skipped"));
            }
            return new CopyPackageVersionsResult(Map.of(), failures);
        }

        // Same verify-before-write ordering as the generic path's own two-pass split: every
        // pending version's source assets are fetched and confirmed present before any version in
        // this batch has anything written to the destination. Each asset is staged to its own
        // temp file rather than held as a byte[] (a whole batch's worth of multi-GB assets could
        // never fit as resident arrays at once); every staged file across the whole batch call,
        // source content and destination rollback snapshots alike, is collected here and deleted
        // exactly once in the finally below, regardless of how the batch finishes.
        List<Path> stagedFiles = new ArrayList<>();
        try {
            Map<String, Map<String, Path>> verifiedContentByVersion = new LinkedHashMap<>();
            for (String version : pendingCopies) {
                Map<String, Path> contentByAsset = new LinkedHashMap<>();
                String effectiveSourceRepository = effectiveSourceRepositoryByVersion.get(version);
                String effectiveSourceRepoId = effectiveSourceRepoIdByVersion.get(version);
                for (String assetName : sourceAssetNamesByVersion.get(version)) {
                    RepositorySidecarManager.StreamedAsset streamed = manager.fetchPackageVersionAssetStreamed(
                                    effectiveSourceRepoId, domain, effectiveSourceRepository, namespace, packageName,
                                    version, assetName)
                            .orElseThrow(() -> new AwsException("InternalServerException", "Could not copy "
                                    + "version '" + version + "' of package '" + packageName + "': its asset '"
                                    + assetName + "' disappeared from the source repository between listing and "
                                    + "fetching it.", 500));
                    Path staged = stageStreamedAsset(streamed);
                    stagedFiles.add(staged);
                    contentByAsset.put(assetName, staged);
                }
                verifiedContentByVersion.put(version, contentByAsset);
            }

            Map<String, SuccessfulPackageVersionInfo> successes = new LinkedHashMap<>();
            for (String version : pendingCopies) {
                String effectiveSourceRepository = effectiveSourceRepositoryByVersion.get(version);
                String effectiveSourceRepoId = effectiveSourceRepoIdByVersion.get(version);
                List<String> destAssetNames = destAssetNamesByVersion.getOrDefault(version, List.of());
                Map<String, Path> originalContent = new LinkedHashMap<>();
                for (String destAssetName : destAssetNames) {
                    manager.fetchPackageVersionAssetStreamed(destRepoId, domain, destinationRepository, namespace,
                                    packageName, version, destAssetName)
                            .ifPresent(streamed -> {
                                Path staged = stageStreamedAsset(streamed);
                                stagedFiles.add(staged);
                                originalContent.put(destAssetName, staged);
                            });
                }
                List<String> touchedAssetNames = new ArrayList<>();
                // Snapshotted immediately before this version's own writes, the same way every other
                // container-backed write path already takes its fence snapshot right before issuing
                // the real write it will later report: recording this version's bytes must still
                // reflect the latest live state even if an earlier version in this same batch call
                // already changed it (there is no shared snapshot spanning the whole batch to go
                // stale as later versions are processed).
                long packageFenceSnapshot = currentContainerBackedPackageFence(region, domain, owner,
                        destinationRepository, format, namespace, packageName);
                long bytesWritten = 0L;
                try {
                    // Every asset this version already held at the destination is deleted first, in
                    // its own phase, before anything new is written: pypiserver's own delete call
                    // (confirmed live) removes every file sharing that exact package name and
                    // version, not just the one asset name passed to it, so deleting a same-named
                    // asset in the middle of a per-asset write loop would silently wipe a sibling
                    // asset (e.g. the wheel of a release also carrying an sdist) already rewritten
                    // earlier in that same loop. Clearing everything up front, before any of this
                    // version's new content exists to be collaterally wiped, is correct for every
                    // format: Reposilite/Verdaccio/BaGetter's own deletes are already scoped to
                    // exactly the asset (or, for npm/nuget, the single asset their formats ever hold
                    // per version) being removed, so doing them first changes nothing for them, and
                    // still satisfies Reposilite's own redeployment:false rejection of a plain PUT
                    // over differing existing content the same way the previous interleaved ordering
                    // did.
                    for (String destAssetName : destAssetNames) {
                        manager.deletePackageVersionAsset(destRepoId, domain, destinationRepository, namespace,
                                packageName, version, destAssetName);
                        touchedAssetNames.add(destAssetName);
                    }
                    for (Map.Entry<String, Path> entry : verifiedContentByVersion.get(version).entrySet()) {
                        String assetName = entry.getKey();
                        long contentLength = Files.size(entry.getValue());
                        manager.copyPackageVersionAsset(effectiveSourceRepoId, domain, effectiveSourceRepository,
                                destRepoId, destinationRepository, namespace, packageName, version, assetName,
                                entry.getValue(), contentLength);
                        if (!touchedAssetNames.contains(assetName)) {
                            touchedAssetNames.add(assetName);
                        }
                        bytesWritten += contentLength;
                    }
                    manager.recordVersionAvailable(destRepoId, domain, destinationRepository, namespace, packageName,
                            version);
                } catch (IOException e) {
                    rollbackContainerBackedVersionWrite(manager, destRepoId, domain, destinationRepository,
                            namespace, packageName, version, originalContent, touchedAssetNames);
                    throw new UncheckedIOException(e);
                } catch (RuntimeException e) {
                    rollbackContainerBackedVersionWrite(manager, destRepoId, domain, destinationRepository,
                            namespace, packageName, version, originalContent, touchedAssetNames);
                    throw e;
                }
                if (bytesWritten > 0) {
                    recordContainerBackedAssetBytes(region, domain, owner, destinationRepository, format, namespace,
                            packageName, bytesWritten, packageFenceSnapshot);
                }
                copyCapturedReadmeIfApplicable(region, domain, owner, effectiveSourceRepository,
                        destinationRepository, format, namespace, packageName, version);
                String resolvedUpstreamSource = resolvedUpstreamSourceByVersion.get(version);
                if (resolvedUpstreamSource != null) {
                    // Resolved from the upstream chain, not the literal sourceRepository named in
                    // the request: there is no claim at sourceRepository itself to carry forward
                    // (nothing was found there at all), so this records a fresh one pointing at
                    // the real, resolved source instead of calling
                    // copyMavenRetainedVersionOriginIfApplicable below, which reads sourceRepository's
                    // own claim and would otherwise just clear the destination's.
                    recordUpstreamRepositoryOriginForCopiedVersion(region, domain, owner, destinationRepository,
                            format, namespace, packageName, version, resolvedUpstreamSource);
                } else {
                    copyMavenRetainedVersionOriginIfApplicable(region, domain, owner, effectiveSourceRepository,
                            destinationRepository, format, namespace, packageName, version);
                }
                // Drops any status override left over from whatever used to be at this destination
                // coordinate (an Archived version this copy's allowOverwrite just replaced, most
                // concretely): the response below reports Published, and a stale override would
                // otherwise keep describing (and keep requireAssetDownloadable blocking downloads of)
                // content that no longer matches what is now really there. A destination that
                // never had an override is an inexpensive no-op (see that method's own javadoc).
                clearContainerBackedStatusOverride(owner, region, domain, destinationRepository, format, namespace,
                        packageName, version);
                String revision = synthesizeContainerBackedRevision(format, destRepoId, namespace, packageName,
                        version);
                successes.put(version, new SuccessfulPackageVersionInfo(revision, "Published"));
            }
            return new CopyPackageVersionsResult(successes, Map.of());
        } finally {
            for (Path staged : stagedFiles) {
                deleteStagedAssetBody(staged);
            }
        }
    }

    /**
     * Stages an already-fetched streamed asset to a temp file via {@link #stageAssetBody}, closing
     * the stream afterward regardless of outcome: {@link #stageAssetBody} itself never closes the
     * body it is handed, since its other caller (a controller's own inbound request stream) owns
     * that separately. Package-private (not {@code private}): the upstream-repository importers
     * (npm/pypi/nuget) reuse this directly to stage an asset read from another repository's own
     * sidecar via {@link RepositorySidecarManager#fetchPackageVersionAssetStreamed}, the same
     * primitive {@link #copyContainerBackedPackageVersions} already uses for a cross-repository
     * read.
     */
    Path stageStreamedAsset(RepositorySidecarManager.StreamedAsset streamed) {
        try {
            return stageAssetBody(streamed.content());
        } finally {
            StreamingResponses.closeQuietly(streamed.content());
        }
    }

    /**
     * Propagates the source version's captured readme to the destination for {@code npm} and
     * {@code pypi}, the only two formats {@link #getPackageVersionReadme} answers from a record
     * captured at publish time rather than live from the sidecar (see that method's own javadoc
     * for why neither sidecar can answer for a specific version after the fact). Without this, a
     * copied npm or pypi version's assets would land correctly at the destination while {@code
     * GetPackageVersionReadme} 404s on it there, even though the source genuinely has one: this
     * bridge's own asset copy has no other way to reach that text, since it lives only in this
     * service's own {@code packageVersionReadmes} map, never in the sidecar content itself.
     *
     * <p>{@code nuget} needs no equivalent call: {@link #getPackageVersionReadme} already answers
     * it live against the sidecar, and the {@code .nupkg} this bridge already copied carries its
     * own embedded readme/nuspec description with it. {@code maven} has no readme concept in
     * Floci at all (absent from {@link #README_FORMATS}).
     *
     * <p>A missing source entry (no capture ever ran for that version, only possible for data
     * from before this call existed) is silently skipped, not treated as a failure: there is
     * nothing to propagate, the same way a version genuinely published with no readme field
     * already records an empty string rather than nothing (see {@link
     * #recordPublishedPackageVersionReadme}'s own callers). Any other failure here is logged and
     * swallowed rather than thrown: this is the same best-effort side channel {@link
     * #recordPublishedPackageVersionReadme}'s own javadoc already describes it as, so it must
     * never turn a copy that otherwise fully succeeded against the real sidecar into a thrown
     * exception over this alone.
     */
    private void copyCapturedReadmeIfApplicable(String region, String domain, String owner, String sourceRepository,
            String destinationRepository, String format, String namespace, String packageName, String version) {
        if (!"npm".equals(format) && !"pypi".equals(format)) {
            return;
        }
        try {
            String sourceKey = packageVersionKey(region, domain, sourceRepository, format, namespace,
                    accountingPackageName(format, packageName), version);
            String readme = packageVersionReadmes.get(ownerScopedKey(owner, sourceKey));
            if (readme == null) {
                return;
            }
            long readmeFenceSnapshot = currentContainerBackedVersionFence(region, domain, owner,
                    destinationRepository, format, namespace, packageName, version);
            recordPublishedPackageVersionReadme(region, domain, owner, destinationRepository, format, namespace,
                    packageName, version, readme, readmeFenceSnapshot);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not copy {0}/{1} package ''{2}'' version ''{3}''''s readme to {4}; the copied "
                    + "version itself still succeeded.", domain, sourceRepository, packageName, version,
                    destinationRepository);
        }
    }

    /**
     * Carries the source version's Maven retention origin into the destination: {@link
     * #versionOrigin} only ever answers from the destination coordinate's own claim, and {@link
     * #copyContainerBackedPackageVersions} copies a version's real asset bytes without copying
     * that claim, so a copied version would otherwise keep reporting whatever origin the
     * destination held before this exact write, even though its real content (and, with {@code
     * allowOverwrite}, its real bytes) just became whatever the source held instead.
     *
     * <p>Replaces the destination's claim outright rather than going through {@link
     * #claimMavenRetainedVersionOrigin}'s own claim-or-reject gate: that gate exists to stop two
     * concurrent writers from mixing sources into a version neither has written to yet, not to
     * protect a claim this exact write, already finished by the time this call runs, has just
     * superseded. Going through it here would silently leave a stale, mismatched claim in place
     * on exactly the case that matters most: overwriting a destination version already retained
     * under a different connection, where the real bytes changed but the losing claim-or-reject
     * call would leave the old origin recorded, pointing at content no longer actually there. A
     * stray finish from whatever attempt held the old claim can never affect this fresh one:
     * {@link #deployMavenAssetUnderVersionFence}'s own episode check already treats a torn-down-
     * and-replaced claim as a hard rejection regardless of its former connection name, the same
     * protection a {@link #deletePackage} tearing down a claim already relies on.
     *
     * <p>A source with no claim at all (a direct publish, not retained from any connection)
     * clears any claim the destination held before this write, rather than leaving a stale one
     * behind: the destination's real content just became the source's own, directly-published
     * bytes, which were never retained from anywhere.
     */
    private void copyMavenRetainedVersionOriginIfApplicable(String region, String domain, String owner,
            String sourceRepository, String destinationRepository, String format, String namespace,
            String packageName, String version) {
        String key = ownerScopedKey(owner, packageVersionKey(region, domain, destinationRepository, format,
                namespace, accountingPackageName(format, packageName),
                normalizedContainerBackedVersion(format, version)));
        Optional<RetainedVersionOriginClaim> sourceClaim = confirmedRetainedVersionOriginClaim(region, domain, owner,
                sourceRepository, format, namespace, packageName, version);
        if (sourceClaim.isEmpty()) {
            retainedVersionOriginConnections.remove(key);
            return;
        }
        long episodeId = retainedVersionOriginEpisodeCounter.incrementAndGet();
        retainedVersionOriginConnections.put(key, new RetainedVersionOriginClaim(sourceClaim.get().originName(),
                sourceClaim.get().originKind(), 0, true, episodeId, sourceClaim.get().entryPoint()));
    }

    /**
     * Records {@code destinationRepository}'s freshly-copied version as genuinely retained from
     * {@code upstreamRepository} (a {@code CopyPackageVersions} call with {@code
     * includeFromUpstream} resolved it from there rather than from the literal {@code
     * sourceRepository} named in the request): written directly as an already-confirmed claim,
     * the same shape {@link #copyMavenRetainedVersionOriginIfApplicable} already uses for a plain
     * copy, since the real write this claim describes has already finished by the time this runs,
     * there is no concurrent writer to arbitrate against the way {@link
     * #claimRetainedVersionOrigin}'s own claim-or-reject gate exists for.
     */
    private void recordUpstreamRepositoryOriginForCopiedVersion(String region, String domain, String owner,
            String destinationRepository, String format, String namespace, String packageName, String version,
            String upstreamRepository) {
        String key = ownerScopedKey(owner, packageVersionKey(region, domain, destinationRepository, format,
                namespace, accountingPackageName(format, packageName),
                normalizedContainerBackedVersion(format, version)));
        long episodeId = retainedVersionOriginEpisodeCounter.incrementAndGet();
        EntryPoint entryPoint = entryPointThrough(owner, region, domain, upstreamRepository, format, namespace,
                packageName, version);
        retainedVersionOriginConnections.put(key, new RetainedVersionOriginClaim(upstreamRepository,
                RetentionOriginKind.UPSTREAM_REPOSITORY, 0, true, episodeId, entryPoint));
    }

    /**
     * Best-effort compensating cleanup for one version's partially-applied destination writes
     * after {@link #copyContainerBackedPackageVersions} hits a failure partway through them:
     * every asset this call itself touched is restored to whatever it held before (if it
     * pre-existed, from {@code originalContent}) or deleted outright (if it was new). Does not
     * attempt to re-create a stale asset it had not yet gotten to deleting, or undo a successful
     * {@link RepositorySidecarManager#recordVersionAvailable} call, since neither leaves the
     * destination in a worse state than before this version's write began. A failure during the
     * rollback itself is logged and swallowed, never thrown over the original failure that
     * triggered it: a best-effort cleanup that cannot fully complete is still strictly no worse
     * than not attempting one, and must never hide the real error behind a cleanup error instead.
     */
    private void rollbackContainerBackedVersionWrite(RepositorySidecarManager manager, String destRepoId,
            String domain, String destinationRepository, String namespace, String packageName, String version,
            Map<String, Path> originalContent, List<String> touchedAssetNames) {
        for (String assetName : touchedAssetNames) {
            try {
                Path original = originalContent.get(assetName);
                if (original != null) {
                    manager.storePackageVersionAsset(destRepoId, domain, destinationRepository, namespace,
                            packageName, version, assetName, original, Files.size(original));
                } else {
                    manager.deletePackageVersionAsset(destRepoId, domain, destinationRepository, namespace,
                            packageName, version, assetName);
                }
            } catch (IOException | RuntimeException rollbackFailure) {
                LOG.warnv(rollbackFailure, "Best-effort rollback could not restore {0}/{1} package ''{2}'' "
                        + "version ''{3}'' asset ''{4}'' after a failed copy; the destination may still be "
                        + "left in a partially-copied state for this version.", domain, destinationRepository,
                        packageName, version, assetName);
            }
        }
    }

    /**
     * {@code true} only when {@code source} and {@code dest} hold the exact same asset names for
     * this version, each fetching to byte-identical content: the container-backed equivalent of
     * {@link #packageVersionContentMatches}, which compares persisted hashes instead since generic
     * assets have one and these don't. Streams both sides against each other rather than fetching
     * either as a resident {@code byte[]}, the same reason {@code ReposiliteSidecarClient
     * #existingArtifactMatches}'s own {@code Path} overload does.
     */
    private static boolean containerBackedVersionContentMatches(RepositorySidecarManager manager,
            String sourceRepoId, String sourceRepository, String destRepoId, String destinationRepository,
            String domain, String namespace, String packageName, String version, List<String> sourceAssetNames,
            List<String> destAssetNames) {
        if (!new LinkedHashSet<>(sourceAssetNames).equals(new LinkedHashSet<>(destAssetNames))) {
            return false;
        }
        for (String assetName : sourceAssetNames) {
            Optional<RepositorySidecarManager.StreamedAsset> source = manager.fetchPackageVersionAssetStreamed(
                    sourceRepoId, domain, sourceRepository, namespace, packageName, version, assetName);
            Optional<RepositorySidecarManager.StreamedAsset> dest = manager.fetchPackageVersionAssetStreamed(
                    destRepoId, domain, destinationRepository, namespace, packageName, version, assetName);
            if (source.isEmpty() != dest.isEmpty()) {
                source.ifPresent(s -> StreamingResponses.closeQuietly(s.content()));
                dest.ifPresent(d -> StreamingResponses.closeQuietly(d.content()));
                return false;
            }
            if (source.isPresent() && !streamsEqual(source.get().content(), dest.get().content())) {
                return false;
            }
        }
        return true;
    }

    /** Reads both streams in lockstep without ever holding either one's content whole, then closes both. */
    private static boolean streamsEqual(InputStream a, InputStream b) {
        try (InputStream closeA = a; InputStream closeB = b) {
            return StreamEquality.contentsMatch(closeA, closeB);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Stages every one of {@code source}'s assets to its own temp file and confirms each one's
     * actual bytes still hash to what its own persisted metadata claims, returning the verified
     * content keyed by asset name. Guards against two distinct ways {@link #readAssetContent}
     * could otherwise hand back the wrong bytes silently: a missing in-memory entry, which it
     * answers with an empty array rather than an error, and disk corruption independent of Floci,
     * which it never checks at all. Thrown as {@code InternalServerException} rather than folded
     * into a per-version {@code CopyPackageVersionsResult} failure: this is this emulator's own
     * storage integrity failing, not a caller-facing outcome any AWS-documented error code for
     * this action describes.
     *
     * <p>Each asset is staged via {@link #openAssetContent} wrapped in an {@link
     * AssetDigestingInputStream} rather than read whole with {@link #readAssetContent}: a source
     * asset can be up to the real 5 GB CodeArtifact quota, far past what a {@code byte[]} can ever
     * hold (~2 GiB), and this digests it in the same single streaming pass that stages it, rather
     * than a separate full-array hash afterward. Every staged file, verified or not, is appended
     * to {@code stagedFiles} so the caller's own batch-wide cleanup deletes it exactly once,
     * including a file staged for an asset that then fails its own hash check.
     */
    private Map<String, Path> verifyAndReadSourceAssets(String owner, CodeArtifactPackageVersion source,
            List<Path> stagedFiles) {
        String sourceKey = packageVersionKey(source.getRegion(), source.getDomainName(), source.getRepositoryName(),
                source.getFormat(), source.getNamespace(), source.getPackageName(), source.getVersion());
        Map<String, Path> verified = new LinkedHashMap<>();
        for (PackageAsset sourceAsset : source.getAssets().values()) {
            AssetDigestingInputStream digesting = new AssetDigestingInputStream(
                    openAssetContent(owner, sourceKey, sourceAsset.getName()), MAX_ASSET_FILE_SIZE_BYTES);
            Path staged;
            try {
                staged = stageAssetBody(digesting);
            } finally {
                // stageAssetBody itself never closes the body it is handed (see
                // stageStreamedAsset's own javadoc); openAssetContent's disk-mode source is a real
                // file handle, so without this it leaks one descriptor per asset copied.
                StreamingResponses.closeQuietly(digesting);
            }
            stagedFiles.add(staged);
            String actualSha256 = digesting.hashesHex().get("SHA-256");
            String expectedSha256 = sourceAsset.getHashes().get("SHA-256");
            if (expectedSha256 == null || !expectedSha256.equalsIgnoreCase(actualSha256)) {
                throw new AwsException("InternalServerException", "Could not copy version '" + source.getVersion()
                        + "' of package '" + source.getPackageName() + "': its asset '" + sourceAsset.getName()
                        + "' is missing from the source repository's storage or no longer matches its recorded "
                        + "hash.", 500);
            }
            verified.put(sourceAsset.getName(), staged);
        }
        return verified;
    }

    /**
     * {@code true} only when {@code source} and {@code dest} would look identical to a client
     * describing either one: same status, and the exact same set of asset names each hashing to
     * the same SHA-256. Compared against the assets' own persisted hashes, the same way {@link
     * #contentMatchesExisting} does for a single asset, rather than re-reading every asset's
     * bytes from both repositories' asset stores.
     */
    private static boolean packageVersionContentMatches(CodeArtifactPackageVersion source,
                                                          CodeArtifactPackageVersion dest) {
        if (!source.getStatus().equals(dest.getStatus())) {
            return false;
        }
        Map<String, PackageAsset> sourceAssets = source.getAssets();
        Map<String, PackageAsset> destAssets = dest.getAssets();
        if (!sourceAssets.keySet().equals(destAssets.keySet())) {
            return false;
        }
        for (Map.Entry<String, PackageAsset> entry : sourceAssets.entrySet()) {
            String sourceSha256 = entry.getValue().getHashes().get("SHA-256");
            String destSha256 = destAssets.get(entry.getKey()).getHashes().get("SHA-256");
            if (sourceSha256 == null || !sourceSha256.equalsIgnoreCase(destSha256)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Actually performs one version's copy: every asset's bytes are read from the source
     * repository's asset store and written into the destination's under the destination's own
     * key, and the destination gets a package-version record of its own with a freshly minted
     * revision (see {@link #copyPackageVersions}'s own javadoc for why it is never the source's).
     *
     * <p>{@code verifiedContent} is every one of {@code source}'s assets, already confirmed by
     * {@link #verifyAndReadSourceAssets} to hash correctly, before this method or any other
     * version in the same batch call had anything written to a destination; this method only
     * ever writes bytes it did not itself have to read or validate.
     *
     * <p>The only way this is reached with an existing destination record already there is the
     * {@code allowOverwrite} path, and the destination ends up with exactly the source's asset
     * set afterward: any asset the old destination version had that the source version does not
     * is deleted, not left behind as an orphan the new record no longer references. That cleanup
     * runs last, after the new assets are written and the new record is committed, not first: a
     * failure partway through writing the new assets must leave the old record and the old assets
     * it still points to both intact and consistent, not a surviving old record pointing at bytes
     * this method already deleted out from under it.
     */
    private CodeArtifactPackageVersion copyGenericPackageVersionAssets(String owner, String region, String domain,
            String destinationRepository, String format, String namespace, String packageName, String version,
            CodeArtifactPackageVersion source, Map<String, Path> verifiedContent) {
        String destKey = packageVersionKey(region, domain, destinationRepository, format, namespace, packageName,
                version);
        CodeArtifactPackageVersion existingDest = packageVersions.getForAccount(owner, destKey).orElse(null);
        Map<String, PackageAsset> copiedAssets = new LinkedHashMap<>();
        for (PackageAsset sourceAsset : source.getAssets().values()) {
            writeAssetContent(owner, destKey, sourceAsset.getName(), verifiedContent.get(sourceAsset.getName()));
            PackageAsset copy = new PackageAsset();
            copy.setName(sourceAsset.getName());
            copy.setSize(sourceAsset.getSize());
            copy.setHashes(sourceAsset.getHashes());
            copiedAssets.put(sourceAsset.getName(), copy);
        }
        CodeArtifactPackageVersion dest = new CodeArtifactPackageVersion();
        dest.setDomainName(domain);
        dest.setDomainOwner(owner);
        dest.setRegion(region);
        dest.setRepositoryName(destinationRepository);
        dest.setFormat(format);
        dest.setNamespace(namespace);
        dest.setPackageName(packageName);
        dest.setVersion(version);
        dest.setStatus(source.getStatus());
        // publishedTime reflects when this version entered THIS repository, not the source
        // repository's own publish time; an Unfinished version carries no publishedTime yet,
        // matching publishPackageVersion's own rule for a version that hasn't been finalized.
        dest.setPublishedTime("Unfinished".equals(source.getStatus()) ? null : Instant.now().getEpochSecond());
        dest.setRevision(newRevision());
        dest.setAssets(copiedAssets);
        packageVersions.putForAccount(owner, destKey, dest);
        if (existingDest != null) {
            for (String staleAssetName : existingDest.getAssets().keySet()) {
                if (!source.getAssets().containsKey(staleAssetName)) {
                    deleteAssetContent(owner, destKey, staleAssetName);
                }
            }
        }
        return dest;
    }

    /**
     * Gets the readme text for one package version. AWS documents this action for npm, pypi, and
     * nuget only (see {@link #README_FORMATS}), unlike every other package-version action here,
     * which accepts the full eight-format set: Maven, Swift, generic, Ruby, and Cargo package
     * versions carry no readme in real CodeArtifact, and this rejects them outright with
     * {@code ValidationException} rather than quietly answering not-found.
     *
     * <p>Neither npm nor pypi can be answered live from the sidecar itself, confirmed directly
     * rather than assumed for either one. npm: a real npm client's publish envelope does carry a
     * per-version {@code readme} (confirmed against a real captured publish fixture), but
     * Verdaccio's own packument response does not echo it back, checked against a live Verdaccio
     * container, which hoists {@code readme} to the top level only, for the single
     * most-recently-published version, truncated to 64K, exactly like real npmjs.org's own
     * documented response shape; the per-version field in a GET response simply does not exist.
     * pypi: pypiserver parses only a distribution's filename, never its embedded metadata (also
     * confirmed directly: its own {@code PkgFile} model has no description-shaped field anywhere,
     * and its {@code /json} route's own code comment says outright "we do not presently have any
     * description/summary"). For both, the one place the text exists at all is the original
     * publish/upload itself (npm's per-version {@code readme} field; pypi's twine upload's
     * {@code description} form field, the real PyPI legacy upload API's field for a distribution's
     * long description, in Markdown or reStructuredText per AWS's own doc wording for this very
     * action); see {@link #recordPublishedPackageVersionReadme}, the only place either is ever
     * captured.
     *
     * <p>nuget differs from both: BaGetter keeps every version's own readme (and nuspec {@code
     * description} fallback) addressable by exact version for as long as that version exists
     * (confirmed directly against its package content controller), so this answers nuget live
     * against the sidecar, through {@link RepositorySidecarManager#fetchPackageVersionReadme},
     * rather than from a record captured at publish time the way npm and pypi need to.
     */
    public PackageVersionReadmeResult getPackageVersionReadme(String region, String domain, String domainOwner,
            String repository, String format, String namespace, String packageName, String version) {
        if (format == null || !README_FORMATS.contains(format)) {
            throw validation("format must be one of " + README_FORMATS + ".");
        }
        requireNonBlank(domain, "domain");
        requireNonBlank(repository, "repository");
        requireNonBlank(packageName, "package");
        requireNonBlank(version, "packageVersion");
        validatePackageToken("packageVersion", version);
        // Found by Qodo review: this used to only check namespace's token syntax, never whether
        // pypi or nuget (neither of which has one) was even given one; a caller-supplied
        // namespace for an existing pypi/nuget version could resolve a readme under a coordinate
        // that format can't actually have, instead of a ValidationException.
        validatePackageCoordinates(format, namespace, packageName, "reading the readme of");
        String owner = effectiveOwner(domainOwner);
        requireRepository(owner, repositoryKey(region, domain, repository), repository);
        if ("nuget".equals(format)) {
            RepositorySidecarManager manager = sidecarRegistry.forFormat(format)
                    .orElseThrow(() -> notFound("Package version '" + version + "' of package '" + packageName
                            + "' was not found.", version, "package-version"));
            String repoId = resolveContainerIdAndBeginUse(format, region, domain, owner, repository, manager);
            try {
                String revision = currentContainerBackedVersionStatus(owner, region, domain, repository, format,
                        namespace, packageName, version, repoId).revision();
                String readme = manager.fetchPackageVersionReadme(repoId, domain, repository, namespace, packageName,
                        version).orElseThrow(() -> notFound("Package version '" + version + "' of package '"
                                + packageName + "' was not found.", version, "package-version"));
                return new PackageVersionReadmeResult(format, namespace, packageName, version, revision, readme);
            } finally {
                endSidecarUse(manager, repoId);
            }
        }
        String repoId = ensureFormatContainerId(format, region, domain, owner, repository);
        String revision = currentContainerBackedVersionStatus(owner, region, domain, repository, format, namespace,
                packageName, version, repoId).revision();
        // npm and pypi: neither can be answered live (see this method's own javadoc), so a
        // version that was never captured here means it was never published.
        String key = packageVersionKey(region, domain, repository, format, namespace,
                accountingPackageName(format, packageName), version);
        String readme = Optional.ofNullable(packageVersionReadmes.get(ownerScopedKey(owner, key)))
                .orElseThrow(() -> notFound("Package version '" + version + "' of package '" + packageName
                        + "' was not found.", version, "package-version"));
        return new PackageVersionReadmeResult(format, namespace, packageName, version, revision, readme);
    }

    /**
     * Captures the readme text for one published npm or pypi package version at the one moment it
     * is ever available: right after the real upload/publish to the sidecar actually succeeded.
     * See {@link #getPackageVersionReadme}'s own javadoc for why both formats need this; neither
     * sidecar can answer for a specific version after the fact.
     *
     * <p>{@code namespace}/{@code packageName}/{@code version} arrive straight from the wire
     * protocol here (an npm publish envelope's own per-version field, or a twine upload's {@code
     * name}/{@code version} form fields), never through {@link #validatePackageToken} the way
     * every JSON-API package operation's own coordinates already are. {@link #escapeKeySegment}'s
     * whole collision-safety argument rests on no namespace/package/version that reaches it ever
     * containing a raw {@code '#'}; silently skipping one that does (rather than escaping or
     * rejecting outright) keeps that invariant true for this new path into {@link #packageVersionKey}
     * without turning a client's publish, which already succeeded against the real sidecar, into a
     * thrown exception over what is only a best-effort readme capture.
     *
     * <p>{@code synchronized}, and re-checks the repository still exists, for the same reason
     * {@code recordContainerBackedAssetBytes}-style accounting calls elsewhere in this codebase
     * do: the caller's own "does this repository still exist" check ran in a separate,
     * already-released {@code synchronized} call ({@link #ensureFormatContainerId}, inside each
     * proxy's own {@code requireRepository} path), before the real HTTP round trip to the sidecar
     * that this call reports the result of. A {@code DeleteRepository} landing in that window
     * would otherwise resurrect a key {@link #deleteRepository} already cleaned up. Re-checking
     * existence here, inside the same {@code synchronized} call that does the write, closes that
     * window the same way every other mutating method here already does.
     *
     * <p>{@code fenceSnapshot} is whatever {@link #currentContainerBackedVersionFence} returned
     * when the proxy called it, right before issuing the real write this call reports the readme
     * of. Without comparing it here too, a publish's readme capture that runs on a delayed callback
     * (npm's own, off the event loop) after a concurrent {@link #deletePackage}, native unpublish,
     * or {@link #deletePackageVersions} call for this exact version has already removed it would
     * resurrect a readme {@link #getPackageVersionReadme} should now 404 on. Raised by Greptile's
     * review: this used to compare against {@link #currentContainerBackedPackageFence} alone, which
     * only ever changes on a whole-package removal, so a single version's own deletion never
     * invalidated a readme capture already in flight for it.
     */
    public synchronized void recordPublishedPackageVersionReadme(String region, String domain, String domainOwner,
            String repository, String format, String namespace, String packageName, String version,
            String readme, long fenceSnapshot) {
        if (!isValidPackageToken(packageName) || !isValidPackageToken(version)
                || (namespace != null && !isValidPackageToken(namespace))) {
            LOG.warnv("Skipping readme capture for {0}/{1} package ''{2}'' version ''{3}'': the namespace, name, "
                    + "or version contains a character (''#'', ''/'', or whitespace) a real CodeArtifact package "
                    + "coordinate cannot have.", domain, repository, packageName, version);
            return;
        }
        String owner = effectiveOwner(domainOwner);
        if (repositories.getForAccount(owner, repositoryKey(region, domain, repository)).isEmpty()) {
            LOG.warnv("Skipping readme capture for {0}/{1}: the repository was deleted while this publish was "
                    + "in flight.", domain, repository);
            return;
        }
        String accountingName = accountingPackageName(format, packageName);
        String fenceKey = packageKey(region, domain, repository, format, namespace, accountingName);
        String key = packageVersionKey(region, domain, repository, format, namespace, accountingName, version);
        long currentFence = Math.max(containerBackedPackageDeletionFence.getOrDefault(ownerScopedKey(owner,
                fenceKey), 0L), containerBackedVersionDeletionFence.getOrDefault(ownerScopedKey(owner, key), 0L));
        if (currentFence != fenceSnapshot) {
            LOG.warnv("Skipping readme capture for {0}/{1} package ''{2}'' version ''{3}'': a DeletePackage or "
                    + "DeletePackageVersions removed it from the {4} sidecar (possibly replaced by a different "
                    + "publish) while this publish was in flight.", domain, repository, packageName, version,
                    format);
            return;
        }
        packageVersionReadmes.put(ownerScopedKey(owner, key), readme == null ? "" : readme);
    }

    // ------------------------------------------------------------ authorization

    public AuthorizationToken getAuthorizationToken(String region, String domain, String domainOwner,
                                                      Long durationSeconds) {
        return getAuthorizationToken(region, domain, domainOwner, durationSeconds, null, null);
    }

    /**
     * A token for {@code domain} issued to {@code creator}, the caller whose policies its uses are checked against. A
     * duration of 0 asked for by a role session lasts until {@code roleSessionExpiration}, when its credentials expire:
     * "A value of 0 will set the expiration of the authorization token to the same expiration of the user's role's
     * temporary credentials." Asked for by any other credential, it lasts the default.
     */
    public AuthorizationToken getAuthorizationToken(String region, String domain, String domainOwner,
                                                      Long durationSeconds, TokenCreator creator,
                                                      Instant roleSessionExpiration) {
        String owner = effectiveOwner(domainOwner);
        requireDomain(owner, domainKey(region, domain), domain);
        long duration = validateTokenDuration(durationSeconds);
        Instant expiration = durationSeconds != null && durationSeconds == 0 && roleSessionExpiration != null
                ? roleSessionExpiration : Instant.now().plusSeconds(duration);
        String token = generateAuthorizationToken();
        authorizationTokens.put(token, new AuthorizationTokenRecord(owner, region, domain, expiration, creator));
        return new AuthorizationToken(token, expiration.getEpochSecond());
    }

    /** A repository's ARN resource, as CodeArtifact names one: {@code repository/<domain>/<repository>}. */
    private static String repositoryResource(String domain, String repository) {
        return "repository/" + domain + "/" + repository;
    }

    /**
     * Resolves a live token issued for exactly this domain, returning the account and Region it
     * was issued under. A Maven request carries no SigV4 header, so there is nothing else to
     * derive the caller's Region or account from: the token itself is both the credential and, on
     * this path, the only source of that scope, the same way a real CodeArtifact authorization
     * token is.
     */
    public Optional<AuthorizationTokenScope> resolveAuthorizationToken(String token, String domain) {
        if (token == null) {
            return Optional.empty();
        }
        AuthorizationTokenRecord record = authorizationTokens.get(token);
        if (record == null) {
            return Optional.empty();
        }
        if (Instant.now().isAfter(record.expiration())) {
            authorizationTokens.remove(token);
            return Optional.empty();
        }
        if (!record.domain().equals(domain)) {
            return Optional.empty();
        }
        return Optional.of(new AuthorizationTokenScope(record.owner(), record.region(), record.creator()));
    }

    /**
     * The seconds a token lasts for the {@code durationSeconds} asked for, from the values botocore's model documents
     * and the default the user guide gives. A request asking for none gets the default, and so does one asking for a
     * number taken alone here, where {@code getAuthorizationToken} gives a role session's 0 its credentials' expiration
     * instead.
     */
    private static long validateTokenDuration(Long durationSeconds) {
        ParameterWindows.Window window = CodeArtifactRequestShapes.window("GetAuthorizationToken",
                "durationSeconds");
        if (durationSeconds == null || window.alone().contains(durationSeconds)) {
            return window.defaultValue();
        }
        if (!window.takes(durationSeconds)) {
            throw validation("durationSeconds must be " + window.alone().stream().map(String::valueOf)
                    .collect(Collectors.joining(", ")) + ", or between " + window.min() + " and " + window.max()
                    + ".");
        }
        return durationSeconds;
    }

    private static String generateAuthorizationToken() {
        byte[] bytes = new byte[TOKEN_RANDOM_BYTES];
        new SecureRandom().nextBytes(bytes);
        return Base64Url.encode(bytes);
    }

    // -------------------------------------------------------------- package groups

    /**
     * Creates a package group. Per the User Guide, a brand-new group starts with every
     * restriction type at {@code INHERIT} (see {@link #resolveEffectiveMode}'s own javadoc for
     * how that resolves): nothing is configured here until a caller calls
     * {@link #updatePackageGroupOriginConfiguration}.
     */
    public synchronized PackageGroupDescriptionView createPackageGroup(String region, String domain,
            String domainOwner, String pattern, String contactInfo, String description, Map<String, String> tags) {
        validatePackageGroupPattern(pattern);
        validateDescription(description);
        requireNonBlank(domain, "domain");
        String owner = effectiveOwner(domainOwner);
        String key = packageGroupKey(region, domain, pattern);
        requireDomain(owner, domainKey(region, domain), domain);
        if (ROOT_PACKAGE_GROUP.equals(pattern) || packageGroups.getForAccount(owner, key).isPresent()) {
            throw conflict("A package group with pattern '" + pattern + "' already exists.", pattern,
                    "package-group");
        }
        // Unlike domains and repositories (MAX_DOMAINS_PER_ACCOUNT, repositoryCountForDomain's own
        // caller), the real CodeArtifact quotas page publishes no numbered "package groups per
        // domain" limit at all (confirmed against docs.aws.amazon.com/codeartifact/latest/ug/
        // service-limits.html's full table), so there is no documented threshold to enforce here.
        String arn = regionResolver.buildArn("codeartifact", region, "package-group/" + domain + encodedPattern(pattern));
        PackageGroup group = new PackageGroup(pattern, arn, domain, owner, region, contactInfo, description,
                Instant.now().getEpochSecond());
        group.setTags(validateTags(tags, Map.of(), pattern, "package-group"));
        packageGroups.putForAccount(owner, key, group);
        List<PackageGroup> all = allPackageGroupsInDomain(owner, region, domain);
        return toDescriptionView(all, group);
    }

    public synchronized PackageGroupDescriptionView deletePackageGroup(String region, String domain,
            String domainOwner, String pattern) {
        requireNonBlank(domain, "domain");
        String owner = effectiveOwner(domainOwner);
        String key = packageGroupKey(region, domain, pattern);
        PackageGroup group = requirePackageGroup(owner, key, pattern);
        if (ROOT_PACKAGE_GROUP.equals(group.getPattern())) {
            // The service's own sentence, as recorded against AWS.
            throw validation("The root package group, '/*', cannot be deleted.");
        }
        List<PackageGroup> all = allPackageGroupsInDomain(owner, region, domain);
        // Computed before the delete removes it from storage: DeletePackageGroup's own documented
        // behavior ("the direct child package groups will become children of the package group's
        // direct parent") is a property of the hierarchy as it stood right before this group was
        // removed, and the response describes this now-deleted group's own view as it last was.
        PackageGroupDescriptionView view = toDescriptionView(all, group);
        packageGroups.deleteForAccount(owner, key);
        return view;
    }

    public PackageGroupDescriptionView describePackageGroup(String region, String domain, String domainOwner,
            String pattern) {
        requireNonBlank(domain, "domain");
        String owner = effectiveOwner(domainOwner);
        PackageGroup group = requirePackageGroup(owner, packageGroupKey(region, domain, pattern), pattern);
        List<PackageGroup> all = allPackageGroupsInDomain(owner, region, domain);
        return toDescriptionView(all, group);
    }

    /** Unlike every other package group action, this one cannot change {@code pattern} or
     * {@code restrictions}: the wire model's own {@code UpdatePackageGroupRequest} carries only
     * {@code contactInfo}/{@code description}, confirmed against {@code service-2.json}. */
    public synchronized PackageGroupDescriptionView updatePackageGroup(String region, String domain,
            String domainOwner, String pattern, String contactInfo, String description) {
        validateDescription(description);
        requireNonBlank(domain, "domain");
        String owner = effectiveOwner(domainOwner);
        String key = packageGroupKey(region, domain, pattern);
        PackageGroup group = requirePackageGroup(owner, key, pattern);
        group.setContactInfo(contactInfo);
        group.setDescription(description);
        packageGroups.putForAccount(owner, key, group);
        List<PackageGroup> all = allPackageGroupsInDomain(owner, region, domain);
        return toDescriptionView(all, group);
    }

    public synchronized UpdatePackageGroupOriginConfigurationResult updatePackageGroupOriginConfiguration(
            String region, String domain, String domainOwner, String pattern, Map<String, String> restrictions,
            List<PackageGroupAllowedRepositoryEdit> addAllowedRepositories,
            List<PackageGroupAllowedRepositoryEdit> removeAllowedRepositories) {
        requireNonBlank(domain, "domain");
        String owner = effectiveOwner(domainOwner);
        String key = packageGroupKey(region, domain, pattern);
        PackageGroup group = requirePackageGroup(owner, key, pattern);
        if (restrictions != null) {
            restrictions.forEach((type, mode) -> {
                if (!PACKAGE_GROUP_RESTRICTION_TYPES.contains(type)) {
                    throw validation("restrictions key must be one of " + PACKAGE_GROUP_RESTRICTION_TYPES + ".");
                }
                if (!PACKAGE_GROUP_MODES.contains(mode)) {
                    throw validation("restrictions value must be one of " + PACKAGE_GROUP_MODES + ".");
                }
            });
        }
        Map<String, PackageGroupRestriction> stored = new LinkedHashMap<>(group.getRestrictions());
        Map<String, Map<String, List<String>>> allowedRepositoryUpdates = new LinkedHashMap<>();
        if (restrictions != null) {
            restrictions.forEach((type, mode) ->
                    stored.put(type, new PackageGroupRestriction(mode, copyAllowedRepositories(stored.get(type)))));
        }
        applyAllowedRepositoryEdits(stored, addAllowedRepositories, "ADDED", allowedRepositoryUpdates);
        applyAllowedRepositoryEdits(stored, removeAllowedRepositories, "REMOVED", allowedRepositoryUpdates);
        group.setRestrictions(stored);
        packageGroups.putForAccount(owner, key, group);
        List<PackageGroup> all = allPackageGroupsInDomain(owner, region, domain);
        return new UpdatePackageGroupOriginConfigurationResult(toDescriptionView(all, group), allowedRepositoryUpdates);
    }

    /** One {@code addAllowedRepositories}/{@code removeAllowedRepositories} list entry. */
    public record PackageGroupAllowedRepositoryEdit(String repositoryName, String originRestrictionType) {}

    /**
     * {@code existing}'s own allowed-repository list, copied so a caller can mutate it without
     * reaching back into stored state, or a fresh empty list when there is no existing restriction
     * to copy from yet. Shared by {@link #updatePackageGroupOriginConfiguration} and {@link
     * #applyAllowedRepositoryEdits}, which both start from the same "copy what's there, or start
     * empty" rule before making their own edit.
     */
    private static List<String> copyAllowedRepositories(PackageGroupRestriction existing) {
        return existing == null ? new ArrayList<>() : new ArrayList<>(existing.getAllowedRepositories());
    }

    private void applyAllowedRepositoryEdits(Map<String, PackageGroupRestriction> stored,
            List<PackageGroupAllowedRepositoryEdit> edits, String updateType,
            Map<String, Map<String, List<String>>> allowedRepositoryUpdates) {
        if (edits == null) {
            return;
        }
        for (PackageGroupAllowedRepositoryEdit edit : edits) {
            // Raised by Qodo's review of this PR: PACKAGE_GROUP_RESTRICTION_TYPES is an immutable
            // List.of(...), whose contains(null) throws NullPointerException rather than returning
            // false, so a request that omits originRestrictionType must be rejected explicitly
            // before reaching it, not left to fall through to a 500.
            if (edit.originRestrictionType() == null
                    || !PACKAGE_GROUP_RESTRICTION_TYPES.contains(edit.originRestrictionType())) {
                throw validation("originRestrictionType must be one of " + PACKAGE_GROUP_RESTRICTION_TYPES + ".");
            }
            validateRepositoryName(edit.repositoryName());
            PackageGroupRestriction existing = stored.get(edit.originRestrictionType());
            List<String> allowedRepositories = copyAllowedRepositories(existing);
            String mode = existing == null ? "INHERIT" : existing.getMode();
            if ("ADDED".equals(updateType)) {
                if (!allowedRepositories.contains(edit.repositoryName())) {
                    allowedRepositories.add(edit.repositoryName());
                }
            } else {
                allowedRepositories.remove(edit.repositoryName());
            }
            stored.put(edit.originRestrictionType(), new PackageGroupRestriction(mode, allowedRepositories));
            allowedRepositoryUpdates
                    .computeIfAbsent(edit.originRestrictionType(), ignored -> new LinkedHashMap<>())
                    .computeIfAbsent(updateType, ignored -> new ArrayList<>())
                    .add(edit.repositoryName());
        }
    }

    public PackageGroupListResult listPackageGroups(String region, String domain, String domainOwner,
            String prefix, Integer maxResults, String nextToken) {
        requireNonBlank(domain, "domain");
        String owner = effectiveOwner(domainOwner);
        requireDomain(owner, domainKey(region, domain), domain);
        List<PackageGroup> all = allPackageGroupsInDomain(owner, region, domain);
        List<PackageGroup> matching = all.stream()
                .filter(g -> prefix == null || g.getPattern().startsWith(prefix))
                .toList();
        PaginatedResult<PackageGroup> page = Pagination.paginate(matching, PackageGroup::getPattern, maxResults,
                nextToken, 100, 1000, "ValidationException");
        List<PackageGroupDescriptionView> views = page.items().stream().map(g -> toDescriptionView(all, g)).toList();
        return new PackageGroupListResult(views, page.nextToken());
    }

    public PackageGroupListResult listSubPackageGroups(String region, String domain, String domainOwner,
            String pattern, Integer maxResults, String nextToken) {
        requireNonBlank(domain, "domain");
        String owner = effectiveOwner(domainOwner);
        PackageGroup group = requirePackageGroup(owner, packageGroupKey(region, domain, pattern), pattern);
        List<PackageGroup> all = allPackageGroupsInDomain(owner, region, domain);
        List<PackageGroup> children = all.stream()
                .filter(candidate -> !candidate.getPattern().equals(group.getPattern()))
                .filter(candidate -> findParent(all, parsedPattern(candidate))
                        .map(PackageGroup::getPattern).filter(p -> p.equals(group.getPattern())).isPresent())
                .toList();
        PaginatedResult<PackageGroup> page = Pagination.paginate(children, PackageGroup::getPattern, maxResults,
                nextToken, 100, 1000, "ValidationException");
        List<PackageGroupDescriptionView> views = page.items().stream().map(g -> toDescriptionView(all, g)).toList();
        return new PackageGroupListResult(views, page.nextToken());
    }

    public ListAllowedRepositoriesForGroupResult listAllowedRepositoriesForGroup(String region, String domain,
            String domainOwner, String pattern, String originRestrictionType, Integer maxResults, String nextToken) {
        requireNonBlank(domain, "domain");
        if (originRestrictionType == null || !PACKAGE_GROUP_RESTRICTION_TYPES.contains(originRestrictionType)) {
            throw validation("originRestrictionType must be one of " + PACKAGE_GROUP_RESTRICTION_TYPES + ".");
        }
        String owner = effectiveOwner(domainOwner);
        PackageGroup group = requirePackageGroup(owner, packageGroupKey(region, domain, pattern), pattern);
        PackageGroupRestriction restriction = group.getRestrictions().get(originRestrictionType);
        List<String> repositories = restriction == null ? List.of() : restriction.getAllowedRepositories();
        PaginatedResult<String> page = Pagination.paginate(repositories, Function.identity(), maxResults, nextToken,
                100, 1000, "ValidationException");
        return new ListAllowedRepositoriesForGroupResult(page.items(), page.nextToken());
    }

    public ListAssociatedPackagesResult listAssociatedPackages(String region, String domain, String domainOwner,
            String pattern, Integer maxResults, String nextToken, boolean preview) {
        requireNonBlank(domain, "domain");
        validatePackageGroupPattern(pattern);
        String owner = effectiveOwner(domainOwner);
        List<PackageGroup> all = allPackageGroupsInDomain(owner, region, domain);
        if (!preview) {
            requirePackageGroup(owner, packageGroupKey(region, domain, pattern), pattern);
        }
        PackageGroupPatterns.ParsedPattern target = PackageGroupPatterns.parse(pattern);
        List<AssociatedPackageView> associated = new ArrayList<>();
        for (PackageCoordinate coordinate : allPackageCoordinatesInDomain(owner, region, domain)) {
            PackageGroupPatterns.PackagePath path = PackageGroupPatterns.packagePath(coordinate.format(),
                    coordinate.namespace(), coordinate.packageName());
            Optional<AssociatedGroupMatch> match = findAssociatedGroup(all, path);
            // preview=true answers "what would be associated with this pattern if it existed",
            // so a package only counts if this hypothetical pattern would actually win the
            // specificity contest against every group that is already real.
            PackageGroupPatterns.MatchStrength targetStrength = PackageGroupPatterns.matchStrength(target, path);
            if (targetStrength == null) {
                continue;
            }
            boolean targetWins = match.isEmpty()
                    || PackageGroupPatterns.compareSpecificity(target, parsedPattern(match.get().group())) > 0
                    || match.get().group().getPattern().equals(pattern);
            if (!targetWins) {
                continue;
            }
            associated.add(new AssociatedPackageView(coordinate.format(), coordinate.namespace(),
                    coordinate.packageName(), targetStrength.name()));
        }
        PaginatedResult<AssociatedPackageView> page = Pagination.paginate(associated,
                v -> v.format() + "::" + escapeKeySegment(v.namespace()) + "::" + escapeKeySegment(v.packageName()),
                maxResults, nextToken, 100, 1000, "ValidationException");
        return new ListAssociatedPackagesResult(page.items(), page.nextToken());
    }

    public GetAssociatedPackageGroupResult getAssociatedPackageGroup(String region, String domain,
            String domainOwner, String format, String namespace, String packageName) {
        requireNonBlank(domain, "domain");
        if (format == null || !PACKAGE_FORMATS.contains(format)) {
            throw validation("format must be one of " + PACKAGE_FORMATS + ".");
        }
        requireNonBlank(packageName, "package");
        String owner = effectiveOwner(domainOwner);
        requireDomain(owner, domainKey(region, domain), domain);
        List<PackageGroup> all = allPackageGroupsInDomain(owner, region, domain);
        PackageGroupPatterns.PackagePath path = PackageGroupPatterns.packagePath(format, namespace, packageName);
        AssociatedGroupMatch match = findAssociatedGroup(all, path)
                .orElseThrow(() -> notFound("No package group in domain '" + domain + "' is associated with "
                        + "package '" + packageName + "'.", packageName, "package"));
        return new GetAssociatedPackageGroupResult(toDescriptionView(all, match.group()), match.strength().name());
    }

    private List<PackageGroup> allPackageGroupsInDomain(String owner, String region, String domain) {
        String prefix = region + "::" + domain + "::";
        return packageGroups.scanForAccount(owner, k -> k.startsWith(prefix));
    }

    private static PackageGroupPatterns.ParsedPattern parsedPattern(PackageGroup group) {
        return PackageGroupPatterns.parse(group.getPattern());
    }

    /**
     * The most specific OTHER group in {@code all} that structurally contains {@code pattern}
     * (every package {@code pattern} can ever match also matches that other group), per the User
     * Guide's own hierarchy rule: "a group's parent is the most specific other existing group
     * that is a strict superset." Recomputed from the current set of groups on every call rather
     * than stored, since {@link #deletePackageGroup}'s own documented behavior (children
     * reparent onto the deleted group's own parent) means this relationship is never stable
     * across a create/delete elsewhere in the domain.
     */
    private Optional<PackageGroup> findParent(List<PackageGroup> all, PackageGroupPatterns.ParsedPattern pattern) {
        PackageGroup best = null;
        PackageGroupPatterns.ParsedPattern bestParsed = null;
        for (PackageGroup candidate : all) {
            PackageGroupPatterns.ParsedPattern candidateParsed = parsedPattern(candidate);
            if (!PackageGroupPatterns.isStrictAncestor(candidateParsed, pattern)) {
                continue;
            }
            if (best == null || PackageGroupPatterns.compareSpecificity(candidateParsed, bestParsed) > 0) {
                best = candidate;
                bestParsed = candidateParsed;
            }
        }
        return Optional.ofNullable(best);
    }

    /**
     * The single group a package is associated with: the most specific group in {@code all}
     * whose pattern matches {@code path} at all (strong or weak), per the User Guide's own
     * "a package is associated with exactly one package group" rule. Every domain holds the root
     * group {@code /*}, which matches every package, so a package of a domain always has one;
     * {@link Optional#empty} is left for a list of groups that has no root.
     */
    private Optional<AssociatedGroupMatch> findAssociatedGroup(List<PackageGroup> all,
            PackageGroupPatterns.PackagePath path) {
        PackageGroup best = null;
        PackageGroupPatterns.ParsedPattern bestParsed = null;
        PackageGroupPatterns.MatchStrength bestStrength = null;
        for (PackageGroup candidate : all) {
            PackageGroupPatterns.ParsedPattern candidateParsed = parsedPattern(candidate);
            PackageGroupPatterns.MatchStrength strength = PackageGroupPatterns.matchStrength(candidateParsed, path);
            if (strength == null) {
                continue;
            }
            int rank = best == null ? 1 : PackageGroupPatterns.compareSpecificity(candidateParsed, bestParsed);
            // Raised by Qodo's review of this PR: two patterns can tie on specificity while
            // differing only by case or separators (e.g. /npm//foo$ and /npm//Foo$), in which case
            // whichever happened to be scanned first used to win regardless of match strength. A
            // package that strongly matches one of them must prefer that one over a tied-rank
            // pattern it only weakly matches, so its enforcement isn't decided by storage order.
            boolean strongDisplacesWeakTie = rank == 0 && strength == PackageGroupPatterns.MatchStrength.STRONG
                    && bestStrength == PackageGroupPatterns.MatchStrength.WEAK;
            if (best == null || rank > 0 || strongDisplacesWeakTie) {
                best = candidate;
                bestParsed = candidateParsed;
                bestStrength = strength;
            }
        }
        return best == null ? Optional.empty() : Optional.of(new AssociatedGroupMatch(best, bestStrength));
    }

    /**
     * Resolves {@code restrictionType}'s real effective mode for {@code group}, walking up to its
     * nearest ancestor with a concrete (non-{@code INHERIT}) setting, per {@code
     * PackageGroupOriginRestriction}'s own documented resolution rule ("the first parent group
     * which does not have a value of INHERIT"). A brand-new group, and the top of any hierarchy
     * that never set this restriction type at all, defaults to {@code ALLOW}: not directly stated
     * for this exact case, but the only reading consistent with the User Guide's "Default package
     * origin control settings" section, which describes a package associated with such a group as
     * seeing {@code ALLOW} for every restriction type.
     */
    private EffectiveModeResult resolveEffectiveMode(List<PackageGroup> all, PackageGroup group,
            String restrictionType) {
        PackageGroup current = group;
        while (true) {
            PackageGroupRestriction restriction = current.getRestrictions().get(restrictionType);
            String mode = restriction == null ? "INHERIT" : restriction.getMode();
            if (!"INHERIT".equals(mode)) {
                return new EffectiveModeResult(mode, current == group ? null : current);
            }
            Optional<PackageGroup> parent = findParent(all, parsedPattern(current));
            if (parent.isEmpty()) {
                return new EffectiveModeResult("ALLOW", null);
            }
            current = parent.get();
        }
    }

    private Map<String, PackageGroupOriginRestrictionView> buildRestrictionsView(List<PackageGroup> all,
            PackageGroup group) {
        Map<String, PackageGroupOriginRestrictionView> views = new LinkedHashMap<>();
        for (String type : PACKAGE_GROUP_RESTRICTION_TYPES) {
            PackageGroupRestriction stored = group.getRestrictions().get(type);
            String rawMode = stored == null ? "INHERIT" : stored.getMode();
            EffectiveModeResult effective = resolveEffectiveMode(all, group, type);
            long repositoriesCount = stored == null ? 0 : stored.getAllowedRepositories().size();
            String inheritedFromArn = effective.inheritedFrom() == null ? null : effective.inheritedFrom().getArn();
            String inheritedFromPattern = effective.inheritedFrom() == null ? null
                    : effective.inheritedFrom().getPattern();
            views.put(type, new PackageGroupOriginRestrictionView(rawMode, effective.mode(), inheritedFromArn,
                    inheritedFromPattern, repositoriesCount));
        }
        return views;
    }

    private PackageGroupDescriptionView toDescriptionView(List<PackageGroup> all, PackageGroup group) {
        Optional<PackageGroup> parent = findParent(all, parsedPattern(group));
        return new PackageGroupDescriptionView(group.getArn(), group.getPattern(), group.getDomainName(),
                group.getDomainOwner(), group.getCreatedTime(), group.getContactInfo(), group.getDescription(),
                buildRestrictionsView(all, group), parent.map(PackageGroup::getArn).orElse(null),
                parent.map(PackageGroup::getPattern).orElse(null));
    }

    /**
     * Resolves {@code group}'s own effective {@code PUBLISH} mode for {@code repository}, folding
     * in {@code ALLOW_SPECIFIC_REPOSITORIES}'s own per-repository allow-list: used by {@link
     * #publishPackageVersion} to decide a direct publish once the package's own origin
     * configuration has already deferred to its group (see that method's own javadoc for the
     * full "BLOCK always wins" interaction this is one half of).
     */
    private boolean groupAllowsPublish(List<PackageGroup> all, PackageGroup group, String repository) {
        return groupAllowsRestriction(all, group, "PUBLISH", repository);
    }

    /**
     * Resolves {@code group}'s own effective mode for {@code restrictionType} (one of {@code
     * PUBLISH}, {@code EXTERNAL_UPSTREAM}, {@code INTERNAL_UPSTREAM}), folding in {@code
     * ALLOW_SPECIFIC_REPOSITORIES}'s own per-repository allow-list: the User Guide's package
     * group origin controls page documents the exact same three modes, the same allow-list
     * shape, for all three restriction types alike, not something specific to {@code PUBLISH}.
     */
    private boolean groupAllowsRestriction(List<PackageGroup> all, PackageGroup group, String restrictionType,
            String repository) {
        EffectiveModeResult effective = resolveEffectiveMode(all, group, restrictionType);
        return switch (effective.mode()) {
            case "ALLOW" -> true;
            case "BLOCK" -> false;
            case "ALLOW_SPECIFIC_REPOSITORIES" -> {
                // Raised by Qodo's review of this PR: ALLOW_SPECIFIC_REPOSITORIES can itself be an
                // INHERITed mode (resolveEffectiveMode walked up to inheritedFrom to find it), in
                // which case the allow-list living on it belongs to that ancestor, not to `group`
                // itself, which has no restriction of its own here at all (its own mode was
                // INHERIT). Reading group's own (absent) restriction instead of the ancestor's
                // rejected every repository the ancestor actually allowed.
                PackageGroup source = effective.inheritedFrom() == null ? group : effective.inheritedFrom();
                PackageGroupRestriction restriction = source.getRestrictions().get(restrictionType);
                yield restriction != null && restriction.getAllowedRepositories().contains(repository);
            }
            default -> throw new IllegalStateException("resolveEffectiveMode must never return " + effective.mode());
        };
    }

    /** Every (format, namespace, packageName) coordinate with at least one real package anywhere
     * in {@code domain}, across every repository, for {@link #listAssociatedPackages}: package
     * groups are domain-wide, so association is checked against every package the domain holds,
     * not just one repository's. */
    private List<PackageCoordinate> allPackageCoordinatesInDomain(String owner, String region, String domain) {
        Set<PackageCoordinate> coordinates = new LinkedHashSet<>();
        String repositoryPrefix = region + "::" + domain + "::";
        for (CodeArtifactRepository repository : repositories.scanForAccount(owner, k -> k.startsWith(repositoryPrefix))) {
            coordinates.addAll(allPackagesInRepository(region, domain, owner, owner, repository.getName(), null)
                    .coordinates());
        }
        return new ArrayList<>(coordinates);
    }

    // -------------------------------------------------------------------- tags

    public synchronized void tagResource(String resourceArn, Map<String, String> newTags) {
        ResourceRef ref = parseResourceArn(resourceArn);
        if ("package-group".equals(ref.type())) {
            String key = packageGroupKey(ref.region(), ref.domain(), ref.packageGroupPattern());
            PackageGroup g = requirePackageGroup(ref.owner(), key, ref.packageGroupPattern());
            g.setTags(validateTags(newTags, g.getTags(), ref.packageGroupPattern(), "package-group"));
            packageGroups.putForAccount(ref.owner(), key, g);
        } else if (ref.repository() == null) {
            String key = domainKey(ref.region(), ref.domain());
            CodeArtifactDomain d = requireDomain(ref.owner(), key, ref.domain());
            d.setTags(validateTags(newTags, d.getTags(), ref.domain(), "domain"));
            domains.putForAccount(ref.owner(), key, d);
        } else {
            String key = repositoryKey(ref.region(), ref.domain(), ref.repository());
            CodeArtifactRepository r = requireRepository(ref.owner(), key, ref.repository());
            r.setTags(validateTags(newTags, r.getTags(), ref.repository(), "repository"));
            repositories.putForAccount(ref.owner(), key, r);
        }
    }

    public synchronized void untagResource(String resourceArn, List<String> tagKeys) {
        ResourceRef ref = parseResourceArn(resourceArn);
        if ("package-group".equals(ref.type())) {
            String key = packageGroupKey(ref.region(), ref.domain(), ref.packageGroupPattern());
            PackageGroup g = requirePackageGroup(ref.owner(), key, ref.packageGroupPattern());
            Map<String, String> tags = new LinkedHashMap<>(g.getTags());
            tagKeys.forEach(tags::remove);
            g.setTags(tags);
            packageGroups.putForAccount(ref.owner(), key, g);
        } else if (ref.repository() == null) {
            String key = domainKey(ref.region(), ref.domain());
            CodeArtifactDomain d = requireDomain(ref.owner(), key, ref.domain());
            Map<String, String> tags = new LinkedHashMap<>(d.getTags());
            tagKeys.forEach(tags::remove);
            d.setTags(tags);
            domains.putForAccount(ref.owner(), key, d);
        } else {
            String key = repositoryKey(ref.region(), ref.domain(), ref.repository());
            CodeArtifactRepository r = requireRepository(ref.owner(), key, ref.repository());
            Map<String, String> tags = new LinkedHashMap<>(r.getTags());
            tagKeys.forEach(tags::remove);
            r.setTags(tags);
            repositories.putForAccount(ref.owner(), key, r);
        }
    }

    public Map<String, String> listTagsForResource(String resourceArn) {
        ResourceRef ref = parseResourceArn(resourceArn);
        if ("package-group".equals(ref.type())) {
            return requirePackageGroup(ref.owner(), packageGroupKey(ref.region(), ref.domain(),
                    ref.packageGroupPattern()), ref.packageGroupPattern()).getTags();
        }
        if (ref.repository() == null) {
            return requireDomain(ref.owner(), domainKey(ref.region(), ref.domain()), ref.domain()).getTags();
        }
        return requireRepository(ref.owner(), repositoryKey(ref.region(), ref.domain(), ref.repository()),
                ref.repository()).getTags();
    }

    @Override
    public void clear() {
        domains.clear();
        repositories.clear();
        packageVersions.clear();
        synchronized (this) {
            packageOriginConfigs.clear();
            migratedOriginConfigAccounts.clear();
        }
        packageGroups.clear();
        containerBackedAssetBytes.clear();
        containerBackedPackageDeletionFence.clear();
        containerBackedVersionDeletionFence.clear();
        packageVersionReadmes.clear();
        containerBackedPackageVersionStatusOverrides.clear();
        containerBackedOverriddenVersionsByPackage.clear();
        containerBackedOverriddenPackagesByRepository.clear();
        retainedVersionOriginConnections.clear();
        authorizationTokens.clear();
        if (inMemory) {
            memoryAssetStore.clear();
        } else {
            deleteAssetRoot();
        }
    }

    // ----------------------------------------------------------------- helpers

    private record ResourceRef(String type, String region, String owner, String domain, String repository,
            String packageGroupPattern) {}

    private ResourceRef parseResourceArn(String resourceArn) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(resourceArn);
        } catch (IllegalArgumentException e) {
            throw validation("resourceArn is not a valid ARN.");
        }
        if (!"codeartifact".equals(arn.service())) {
            throw validation("resourceArn must be a CodeArtifact ARN.");
        }
        // split(..., -1) keeps a trailing empty segment, since a package group pattern can itself
        // end in a '/' component (a namespace-less format's pattern, e.g. "/python//requests$"),
        // which the default split() would otherwise silently drop.
        String[] parts = arn.resource().split("/", -1);
        if (parts.length == 2 && "domain".equals(parts[0])) {
            return new ResourceRef("domain", arn.region(), arn.accountId(), parts[1], null, null);
        }
        if (parts.length == 3 && "repository".equals(parts[0])) {
            return new ResourceRef("repository", arn.region(), arn.accountId(), parts[1], parts[2], null);
        }
        if (parts.length >= 3 && "package-group".equals(parts[0])) {
            // The pattern's own literal '/' separators were split apart along with the ARN's;
            // rejoin everything after the domain and restore the pattern's leading '/'.
            String pattern = decodedPattern("/" + String.join("/", Arrays.asList(parts).subList(2, parts.length)));
            return new ResourceRef("package-group", arn.region(), arn.accountId(), parts[1], null, pattern);
        }
        throw validation("resourceArn must reference a domain, a repository, or a package group.");
    }

    /**
     * A package group's pattern as its ARN holds it, percent-encoded with lower-case hex digits, its {@code /} kept, as
     * CodeArtifact writes it: {@code /npm/group/*} is {@code /npm/group/%2a}, and a pattern ending {@code $} ends
     * {@code %24}.
     */
    static String encodedPattern(String pattern) {
        return StoredResourceArns.percentEncoded(pattern, true);
    }

    /**
     * The ARN CodeArtifact stores for the package group an ARN names, however the ARN spells its pattern
     * ({@code %2A} or {@code %2a}), as the tag handlers read it; empty for another ARN, or a group it does not hold.
     */
    public Optional<String> storedPackageGroupArn(String arn) {
        try {
            ResourceRef ref = parseResourceArn(arn);
            if (!"package-group".equals(ref.type())) {
                return Optional.empty();
            }
            return Optional.of(requirePackageGroup(ref.owner(), packageGroupKey(ref.region(), ref.domain(),
                    ref.packageGroupPattern()), ref.packageGroupPattern()).getArn());
        } catch (AwsException notHeld) {
            return Optional.empty();
        }
    }

    /**
     * The ARN of a package an ARN names with its name normalized as CodeArtifact stores it and AWS writes it in ARNs
     * ("the normalized name must be used in CodeArtifact CLI or API requests ... and in ARNs"): a PyPI package's
     * lowercased, each run of {@code .}, {@code -} and {@code _} one {@code -}, a NuGet package's lowercased; empty
     * for another ARN, or one whose name is normalized already.
     */
    public Optional<String> normalizedPackageArn(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "codeartifact")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String[] parts = parsed.resource().split("/", -1);
        if (parts.length != 6 || !"package".equals(parts[0]) || parts[5].isEmpty() || parts[5].contains("*")) {
            return Optional.empty();
        }
        String normalized = accountingPackageName(parts[3], parts[5]);
        if (normalized.equals(parts[5])) {
            return Optional.empty();
        }
        parts[5] = normalized;
        return Optional.of(new AwsArnUtils.Arn(parsed.partition(), parsed.service(), parsed.region(), parsed.accountId(),
                String.join("/", parts)).toString());
    }

    /** A package group's pattern from its ARN, each percent-encoded byte decoded. */
    private static String decodedPattern(String encoded) {
        try {
            return URLDecoder.decode(encoded.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformed) {
            throw validation("resourceArn is not a valid package group ARN.");
        }
    }

    private String effectiveOwner(String domainOwner) {
        if (domainOwner == null || domainOwner.isBlank()) {
            return regionResolver.getAccountId();
        }
        if (!ACCOUNT_ID.matcher(domainOwner).matches()) {
            throw validation("domainOwner must be a 12-digit account ID.");
        }
        return domainOwner;
    }

    private int repositoryCountForDomain(String owner, String region, String domain) {
        return repositories.scanForAccount(owner, k -> k.startsWith(region + "::" + domain + "::")).size();
    }

    /**
     * Sums every stored {@link PackageAsset}'s size across the domain's repositories, plus
     * whatever each repository's Maven/npm/pypi/nuget proxy has reported through
     * {@link #recordContainerBackedAssetBytes}, for {@code DescribeDomain}'s {@code
     * assetSizeBytes}.
     *
     * <p>Scoped per-repository (via each live repository's own key prefix) rather than one scan
     * over the whole domain: a defense-in-depth match for the per-repository prefix every read
     * path here already uses, not a load-bearing one by itself. {@link #deleteRepository} deletes
     * a repository's {@code packageVersions} records (and their asset content) and
     * {@code containerBackedAssetBytes} outright, by that same prefix, specifically so a
     * repository recreated under the same name can never inherit either; this method's own
     * per-repository scoping means that even a future gap in that cleanup would still only risk
     * double-scanning live data, never resurrecting a deleted repository's orphaned bytes into a
     * same-named replacement's total.
     */
    private long assetSizeBytesForDomain(String owner, String region, String domain) {
        long total = 0L;
        for (CodeArtifactRepository r : repositories.scanForAccount(owner, k -> k.startsWith(region + "::" + domain
                + "::"))) {
            String repositoryPrefix = region + "::" + domain + "::" + r.getName() + "::";
            for (CodeArtifactPackageVersion pv : packageVersions.scanForAccount(owner,
                    k -> k.startsWith(repositoryPrefix))) {
                for (PackageAsset asset : pv.getAssets().values()) {
                    total += asset.getSize();
                }
            }
            String ownerScopedRepositoryPrefix = ownerScopedKey(owner, repositoryPrefix);
            for (Map.Entry<String, Long> entry : containerBackedAssetBytes.entrySet()) {
                if (entry.getKey().startsWith(ownerScopedRepositoryPrefix)) {
                    total += entry.getValue();
                }
            }
        }
        return total;
    }

    /**
     * A snapshot each format proxy takes right before issuing its real write to the sidecar
     * (Reposilite/Verdaccio/pypiserver), to pass into {@link #recordContainerBackedAssetBytes}
     * once that write (and the proxy's own decision that it actually wrote something new)
     * completes. Comparing the two there detects not just that the package existed when the
     * write was issued, but that no {@link #deletePackage} has completed in between: a package
     * deleted and republished under the same name while an npm publish's accounting runs on a
     * delayed callback (its own Vert.x response arriving well after this snapshot was taken, long
     * after Maven's or pypi's near-immediate inline accounting would have run) must not have the
     * first publish's bytes misattributed to the second. {@code deletePackage}'s container-backed
     * branch bumps the counter behind this snapshot on any deletion it actually goes through with,
     * real content or an origin-config-only package alike, never a no-op where neither existed to
     * begin with (that case 404s outright instead); so does {@link #forgetContainerBackedPackage},
     * for the one other way a container-backed package's
     * real content can disappear: a real npm client's native {@code npm unpublish}, which the
     * pinned Verdaccio image (configured with {@code unpublish: $all}) honors on its own wire
     * protocol without ever calling {@code deletePackage} (confirmed: {@code
     * CodeArtifactNpmDataPlane} forwards it straight through, detecting only enough of its shape
     * to call {@code forgetContainerBackedPackage} afterward). Maven and pypi have no such native
     * delete of their own to worry about. A snapshot that still matches at record time proves
     * neither of those two paths has removed whatever now answers to this name. Cheap and
     * lock-free (a {@code ConcurrentHashMap} read), unlike the sidecar round trip this replaces,
     * so it never costs a proxy anything to call this inline, even on a Vert.x event-loop thread.
     */
    public long currentContainerBackedPackageFence(String region, String domain, String domainOwner,
            String repository, String format, String namespace, String packageName) {
        String owner = effectiveOwner(domainOwner);
        String key = packageKey(region, domain, repository, format, namespace, accountingPackageName(format,
                packageName));
        return containerBackedPackageDeletionFence.getOrDefault(ownerScopedKey(owner, key), 0L);
    }

    /**
     * Same purpose as {@link #currentContainerBackedPackageFence}, narrowed to one version: a
     * snapshot a format proxy takes right before issuing a real per-version write (an npm publish's
     * own readme, or pypi's twine upload description), for {@link
     * #recordPublishedPackageVersionReadme} to compare against once that write completes. Unlike
     * byte accounting, which only ever runs for a whole package at a time (see {@link
     * #recordContainerBackedAssetBytes}'s own javadoc) and so has no per-version snapshot of its
     * own, a captured readme is keyed per version, and {@link #deletePackageVersions} can remove
     * just one version's readme without touching its siblings'. Raised by Greptile's review:
     * {@link #deletePackageVersions} cleared a deleted version's own captured readme without
     * bumping any fence at all, so a publish callback already in flight for that exact version,
     * delayed past the delete (Verdaccio's own response arriving well after this emulator's side of
     * the delete already finished), would resurrect the readme it just removed. Returns whichever
     * of the package-wide fence or this version's own is higher, so a snapshot taken here still
     * catches a whole-package removal ({@link #deletePackage}, or a native {@code npm unpublish}
     * via {@link #forgetContainerBackedPackage}) exactly the way {@link
     * #currentContainerBackedPackageFence} already does on its own. {@link #disposePackageVersions}'s
     * container-backed branch also bumps this version's own fence once it actually deletes real
     * assets, for the same reason: {@code CodeArtifactMavenExternalConnectionImporter} takes its
     * own snapshot before fetching from a public source and re-checks it right before writing each
     * asset back, so a disposal that lands while that fetch is in flight is never silently undone.
     */
    public long currentContainerBackedVersionFence(String region, String domain, String domainOwner,
            String repository, String format, String namespace, String packageName, String version) {
        String owner = effectiveOwner(domainOwner);
        String accountingName = accountingPackageName(format, packageName);
        String packageFenceKey = ownerScopedKey(owner, packageKey(region, domain, repository, format, namespace,
                accountingName));
        String versionFenceKey = ownerScopedKey(owner, packageVersionKey(region, domain, repository, format,
                namespace, accountingName, version));
        return Math.max(containerBackedPackageDeletionFence.getOrDefault(packageFenceKey, 0L),
                containerBackedVersionDeletionFence.getOrDefault(versionFenceKey, 0L));
    }

    /**
     * Adds {@code bytes} to the running total CodeArtifact's own storage tracks for one
     * Maven/npm/pypi/nuget package, independent of whatever that sidecar could report back later:
     * Maven, npm, and pypi expose no enumeration cheap enough for {@link #assetSizeBytesForDomain}
     * to query live (the same reason {@link #describePackageVersion} can't bridge to any of the
     * three either). nuget's BaGetter sidecar actually could answer a per-package byte total cheaply
     * through its own flat container listing, but this stays the uniform mechanism across every
     * container-backed format rather than special-casing the one sidecar that happens to support
     * it, the same reasoning {@link #deleteContainerBackedPackageIfPresent} already applies by
     * always asking the sidecar instead of trusting a stored shortcut.
     * Called by each format's own proxy only once it has already decided, in its own terms, that a
     * real write just happened: never for an idempotent short-circuit (nothing new was written) or
     * a rejected conflict (Reposilite's {@code redeployment: false}, Verdaccio's native reject, or
     * this emulator's own pypi preflight), since neither actually adds any bytes.
     * {@code packageFenceSnapshot} is whatever {@link #currentContainerBackedPackageFence} returned
     * when the proxy called it, right before issuing that write.
     *
     * <p>{@code namespace}/{@code packageName} here come straight from the wire protocol (a Maven
     * GAV path segment, an npm scope/name, a twine form field), never through
     * {@link #validatePackageCoordinates}/{@link #validatePackageToken} the way every JSON-API
     * package operation's own namespace/packageName already is. {@link #escapeKeySegment}'s whole
     * collision-safety argument rests on no namespace/package/version that reaches it ever
     * containing a raw {@code '#'}; silently skipping one that does (rather than escaping or
     * rejecting outright) keeps that invariant true for this one new path into
     * {@link #packageKey} without turning a client's publish, which already succeeded against the
     * real sidecar, into a thrown exception over what is only a best-effort accounting side
     * channel.
     *
     * <p>Unlike every other mutating method here, the caller's own "does this repository still
     * exist" check ({@code ensureFormatContainerId}, inside each proxy's own {@code requireScope}/
     * {@code requireRepository} path) ran in a separate, already-released {@code synchronized}
     * call, before the real HTTP round trip to the sidecar that this call reports the result of.
     * A {@code DeleteRepository} landing in that window, after the sidecar write already
     * succeeded but before this call runs, would otherwise resurrect a key {@code deleteRepository}
     * already cleaned up: invisible to {@code DescribeDomain} while the repository stays deleted
     * (its domain-sum loop only walks live repositories), but inherited the moment a repository is
     * recreated under the same name, since this key is name-based with no fresh id the way {@code
     * sidecarContainerIds} deliberately gets one. Re-checking existence here, inside the same
     * {@code synchronized} call that does the write, closes that window the same way every other
     * method's single-call check-then-act already does.
     *
     * <p>The repository check above does not catch the same window opening for
     * {@link #deletePackage} instead of {@link #deleteRepository}: the repository stays alive,
     * only the one package underneath it is gone, and {@link #assetSizeBytesForDomain}'s
     * per-repository scan would then count a phantom entry for a package that no longer exists, or
     * misattribute it to whatever was republished under the same name. The fence comparison below
     * closes that window precisely, with no sidecar round trip (and so no lock-held network call,
     * and no event-loop-blocking call from an async proxy like npm's) needed to do it.
     */
    public synchronized void recordContainerBackedAssetBytes(String region, String domain, String domainOwner,
            String repository, String format, String namespace, String packageName, long bytes,
            long packageFenceSnapshot) {
        if (!isValidPackageToken(packageName) || (namespace != null && !isValidPackageToken(namespace))) {
            LOG.warnv("Skipping container-backed asset byte accounting for {0}/{1} package ''{2}'': namespace or "
                    + "package name contains a character (''#'', ''/'', or whitespace) a real CodeArtifact package "
                    + "coordinate cannot have.", domain, repository, packageName);
            return;
        }
        String owner = effectiveOwner(domainOwner);
        if (repositories.getForAccount(owner, repositoryKey(region, domain, repository)).isEmpty()) {
            LOG.warnv("Skipping container-backed asset byte accounting for {0}/{1}: the repository was deleted "
                    + "while this publish was in flight.", domain, repository);
            return;
        }
        String key = packageKey(region, domain, repository, format, namespace, accountingPackageName(format,
                packageName));
        long currentFence = containerBackedPackageDeletionFence.getOrDefault(ownerScopedKey(owner, key), 0L);
        if (currentFence != packageFenceSnapshot) {
            LOG.warnv("Skipping container-backed asset byte accounting for {0}/{1} package ''{2}'': a "
                    + "DeletePackage removed it from the {3} sidecar (possibly replaced by a different publish) "
                    + "while this publish was in flight.", domain, repository, packageName, format);
            return;
        }
        String ownerScopedKey = ownerScopedKey(owner, key);
        long existing = containerBackedAssetBytes.getOrDefault(ownerScopedKey, 0L);
        containerBackedAssetBytes.put(ownerScopedKey, existing + bytes);
    }

    /** Completes a sidecar publish only while its lease belongs to the same repository creation. */
    public synchronized void completeContainerBackedPublishIfCurrentRepository(String region, String domain,
            String domainOwner, String repository, String repositoryContainerId, String format, String packageName,
            String version, long bytes, long packageFenceSnapshot, String expectedRevisionOrNull, String readme,
            long readmeFenceSnapshot) {
        String owner = effectiveOwner(domainOwner);
        if (!isCurrentRepositorySidecar(owner, region, domain, repository, format, repositoryContainerId)) {
            LOG.warnv("Skipping {0} publish bookkeeping for {1}/{2}: the repository was replaced while its "
                    + "sidecar request was in flight.", format, domain, repository);
            return;
        }
        recordContainerBackedAssetBytes(region, domain, owner, repository, format, null, packageName, bytes,
                packageFenceSnapshot);
        boolean hasVersion = version != null && !version.isBlank();
        if ("nuget".equals(format) || hasVersion) {
            forgetContainerBackedStatusOverrideIfUnchanged(region, domain, owner, repository, format, null,
                    packageName, version, expectedRevisionOrNull);
        }
        if ("pypi".equals(format) && hasVersion) {
            recordPublishedPackageVersionReadme(region, domain, owner, repository, format, null, packageName,
                    version, readme, readmeFenceSnapshot);
        }
    }

    /**
     * Cleans up this service's own byte accounting, deletion fence, and captured readmes for one
     * container-backed package after something other than {@link #deletePackage} removed it
     * directly from the sidecar: specifically, a real npm client's native {@code npm unpublish},
     * which the pinned Verdaccio image (configured with {@code unpublish: $all}) honors on its own
     * wire protocol, bypassing {@link #deletePackage} entirely (confirmed: {@code
     * CodeArtifactNpmDataPlane} forwards any request that is not a publish straight through).
     * {@link #deletePackage}'s own container-backed branch already does all three of these same
     * things as part of deleting the real sidecar content too; this is that same bookkeeping on
     * its own, for when the sidecar content is already gone by a path {@link #deletePackage} never
     * saw. Without the readme cleanup here, {@link #getPackageVersionReadme} would keep answering
     * for a package a real npm registry (and real CodeArtifact) now 404s on, forever, since nothing
     * else ever revisits that store once it's written.
     *
     * <p>{@code namespace}/{@code packageName} come straight from the wire protocol here too (the
     * unpublish request's own path), so this guards the same escape-collision invariant
     * {@link #recordContainerBackedAssetBytes} does, the same way and for the same reason.
     */
    public synchronized void forgetContainerBackedPackage(String region, String domain, String domainOwner,
            String repository, String repositoryContainerId, String format, String namespace, String packageName) {
        if (!isValidPackageToken(packageName) || (namespace != null && !isValidPackageToken(namespace))) {
            LOG.warnv("Ignoring a native unpublish of {0}/{1} package ''{2}'': namespace or package name contains "
                    + "a character (''#'', ''/'', or whitespace) a real CodeArtifact package coordinate cannot have.",
                    domain, repository, packageName);
            return;
        }
        String owner = effectiveOwner(domainOwner);
        if (!isCurrentRepositorySidecar(owner, region, domain, repository, format, repositoryContainerId)) {
            return;
        }
        String key = packageKey(region, domain, repository, format, namespace, accountingPackageName(format,
                packageName));
        String ownerScopedKey = ownerScopedKey(owner, key);
        containerBackedAssetBytes.remove(ownerScopedKey);
        containerBackedPackageDeletionFence.put(ownerScopedKey, containerBackedPackageDeletionCounter.incrementAndGet());
        // Same key as the accounting/fence entries above: recordPublishedPackageVersionReadme now
        // normalizes through accountingPackageName the same way (see its own javadoc), so this
        // prefix matches whatever it wrote regardless of format.
        String readmePrefix = ownerScopedKey + "::";
        packageVersionReadmes.keySet().stream()
                .filter(k -> k.startsWith(readmePrefix))
                .toList()
                .forEach(packageVersionReadmes::remove);
        // Same key/prefix, same reasoning: a native unpublish removed this package's real sidecar
        // content directly, so any status override updatePackageVersionsStatus/
        // disposePackageVersions previously recorded for one of its versions would otherwise keep
        // describing a package that, as far as the sidecar is concerned, no longer exists at all.
        containerBackedPackageVersionStatusOverrides.keySet().stream()
                .filter(k -> k.startsWith(readmePrefix))
                .toList()
                .forEach(containerBackedPackageVersionStatusOverrides::remove);
        containerBackedOverriddenVersionsByPackage.remove(ownerScopedKey);
        if (namespace == null) {
            Set<String> packageNames = containerBackedOverriddenPackagesByRepository.get(
                    ownerScopedKey(owner, repositoryFormatKey(region, domain, repository, format)));
            if (packageNames != null) {
                packageNames.remove(accountingPackageName(format, packageName));
            }
        }
    }

    /**
     * The fence and {@code containerBackedAssetBytes} are both process-wide plain
     * {@code ConcurrentHashMap}s, not account-scoped storage the way every durable store here is,
     * so the account has to be folded into the key explicitly rather than relying on an
     * {@code AccountAwareStorageBackend} to keep two accounts' identical-looking package keys
     * apart.
     */
    private static String ownerScopedKey(String owner, String packageKey) {
        return owner + "::" + packageKey;
    }

    /**
     * A package's name as CodeArtifact stores it and AWS writes it in ARNs ("the normalized name must be used in
     * CodeArtifact CLI or API requests ... and in ARNs"), the name a package manager's publish of it is checked on.
     */
    static String normalizedPackageName(String format, String packageName) {
        return accountingPackageName(format, packageName);
    }

    /**
     * The same PEP 503 project-name normalization {@code PypiserverSidecarClient} applies before
     * every lookup against the real pypiserver sidecar (lowercase, runs of {@code -_.} collapsed
     * to one {@code -}), applied here too, only for pypi's own accounting/fence key: pypiserver
     * treats case- and punctuation-equivalent spellings as the same package, so an upload spelled
     * one way and a later {@code DeletePackage} spelled another must still address the same byte
     * count and the same fence entry, the way they already address the same sidecar package.
     * {@code packageOriginConfigs} uses this same normalized spelling too (found by Greptile's
     * review of the nuget external-connection work: a {@code PutPackageOriginConfiguration} call
     * and a later request for the same package must resolve to the same restriction regardless of
     * which casing/punctuation either one happened to use).
     */
    private static String accountingPackageName(String format, String packageName) {
        if ("pypi".equals(format)) {
            return packageName.toLowerCase(Locale.ROOT).replaceAll("[-_.]+", "-");
        }
        // AWS's own NuGet normalization doc: "CodeArtifact normalizes NuGet package names by
        // converting all letters to lowercase," with no further collapsing the way pypi's PEP 503
        // normalization does, so this never needs anything beyond a case change.
        if ("nuget".equals(format)) {
            return packageName.toLowerCase(Locale.ROOT);
        }
        return packageName;
    }

    /**
     * Raised by Greptile's review of this PR: the override map's own key building left {@code
     * version} exactly as the caller spelled it, while {@link BagetterSidecarClient}'s own version
     * matching (see {@link #synthesizeContainerBackedRevision}'s own javadoc) already treats two
     * equivalent NuGet spellings (AWS's own worked example, {@code 1.00} and {@code 1.0.0}) as the
     * same stored version. Without this, archiving one spelling left the other still resolving to
     * the implicit {@code Published} default everywhere an override is read, exactly like
     * {@link #accountingPackageName} already normalizes the package name half of the same key for
     * pypi/nuget; this is its version-string counterpart, applied only for {@code nuget} since
     * Maven/npm/pypi match the literal version string with no such aliasing to account for.
     */
    private static String normalizedContainerBackedVersion(String format, String version) {
        return "nuget".equals(format) ? NuGetVersions.normalize(version) : version;
    }

    private int domainCountForAccount(String owner, String region) {
        return domains.scanForAccount(owner, k -> k.startsWith(region + "::")).size();
    }

    /**
     * Rejects a transitive cycle, not just a direct self-reference: no AWS documentation was found
     * confirming CreateRepository/UpdateRepository rejects a cycle specifically (unlike the direct
     * self-reference check below, nothing here cites an AWS error for this), so this is implemented
     * defensively, by analogy with that same check's own spirit, rather than a confirmed AWS
     * behavior. Checked by walking each candidate upstream's own transitive closure, using the
     * graph as currently stored (before this update commits): if {@code repository} itself is
     * already reachable from a candidate, adding that candidate would close a cycle, whichever
     * direction it was introduced from (this repository adding an upstream that already reaches
     * back to it, or discovered symmetrically when that upstream later tries to add this repository
     * in turn, since at that point this repository already transitively reaches it). Uses {@link
     * UpstreamRepositoryResolver#isReachable}, not {@link UpstreamRepositoryResolver#resolveSearchOrder},
     * deliberately: the latter is capped at {@link UpstreamRepositoryResolver#MAX_RESOLUTION_REPOSITORIES}
     * to match AWS's own documented per-resolution search quota, but a domain can hold up to 1,000
     * repositories, so a cycle whose closing edge sits beyond that cap would otherwise pass
     * validation and persist undetected.
     */
    private void validateUpstreams(String owner, String region, String domain, String repository,
                                    List<String> upstreams) {
        if (upstreams == null) {
            return;
        }
        if (upstreams.size() > 10) {
            throw new AwsException("ServiceQuotaExceededException",
                    "A repository can have a maximum of 10 direct upstream repositories.", 402,
                    resourceFields(repository, "repository"));
        }
        for (String upstream : upstreams) {
            if (upstream.equals(repository)) {
                throw validation("A repository cannot be its own upstream.");
            }
            if (repositories.getForAccount(owner, repositoryKey(region, domain, upstream)).isEmpty()) {
                throw notFound("Upstream repository '" + upstream + "' was not found in domain '" + domain + "'.",
                        upstream, "repository");
            }
            if (UpstreamRepositoryResolver.isReachable(upstream, repository,
                    upstreamsOfFunction(owner, region, domain))) {
                throw validation("Repository '" + upstream + "' already has '" + repository + "' in its own "
                        + "upstream chain; adding it as an upstream here would create a cycle.");
            }
        }
    }

    /**
     * The priority-ordered, deduplicated, cycle-safe chain of repositories AWS searches when
     * resolving a package-manager request against {@code repository}'s own {@code upstreams}
     * (never including {@code repository} itself), depth-first in list order; see {@link
     * UpstreamRepositoryResolver}'s own javadoc.
     */
    List<String> resolveUpstreamSearchOrder(String region, String domain, String domainOwner, String repository) {
        String owner = effectiveOwner(domainOwner);
        return UpstreamRepositoryResolver.resolveSearchOrder(repository, upstreamsOfFunction(owner, region, domain));
    }

    private Function<String, List<String>> upstreamsOfFunction(String owner, String region, String domain) {
        return repositoryName -> repositories.getForAccount(owner, repositoryKey(region, domain, repositoryName))
                .map(CodeArtifactRepository::getUpstreams)
                .orElse(List.of());
    }

    // Used by DeleteDomain too: AWS returns ResourceNotFoundException for a missing domain there,
    // although the API reference does not declare it on that operation.
    private CodeArtifactDomain requireDomain(String owner, String key, String domainName) {
        if (domainName == null || domainName.isBlank()) {
            throw validation("domain is required.");
        }
        return domains.getForAccount(owner, key)
                .orElseThrow(() -> notFound("Domain not found.", domainName, "domain"));
    }

    private CodeArtifactRepository requireRepository(String owner, String key, String repositoryName) {
        if (repositoryName == null || repositoryName.isBlank()) {
            throw validation("repository is required.");
        }
        return repositories.getForAccount(owner, key)
                .orElseThrow(() -> notFound("Repository not found.", repositoryName, "repository"));
    }

    private PackageGroup requirePackageGroup(String owner, String key, String pattern) {
        if (pattern == null || pattern.isBlank()) {
            throw validation("packageGroup is required.");
        }
        return packageGroups.getForAccount(owner, key)
                .orElseThrow(() -> notFound("Package group with pattern '" + pattern + "' was not found.",
                        pattern, "package-group"));
    }

    private static void validatePackageGroupPattern(String pattern) {
        if (pattern == null || pattern.length() < 2 || pattern.length() > 520
                || !PACKAGE_GROUP_PATTERN_TOKEN.matcher(pattern).matches()) {
            throw validation("packageGroup must be 2-520 characters with no control characters or whitespace.");
        }
        // Surfaces a malformed pattern (missing '/', bad terminator, too many components) as a
        // clean ValidationException up front, rather than letting it reach matching/hierarchy
        // logic later and fail in a way that looks like an internal error.
        try {
            PackageGroupPatterns.parse(pattern);
        } catch (IllegalArgumentException e) {
            throw validation("packageGroup pattern is invalid: " + e.getMessage());
        }
    }

    private void checkRevision(String currentRevision, String requestedRevision, String resourceId,
                                String resourceType) {
        if (requestedRevision != null && !requestedRevision.equals(currentRevision)) {
            throw conflict("The policy revision does not match the current policy revision.", resourceId,
                    resourceType);
        }
    }

    private static String newRevision() {
        return UUID.randomUUID().toString();
    }

    private static void validatePolicyDocument(String policyDocument) {
        if (policyDocument == null || policyDocument.isBlank() || policyDocument.length() > 7168) {
            throw validation("policyDocument must be 1-7168 characters.");
        }
    }

    private static void validateDescription(String description) {
        if (description != null && description.length() > 1000) {
            throw validation("description must be at most 1000 characters.");
        }
    }

    /**
     * {@code domain} is required on every operation that takes it, but a repository-scoped
     * lookup only guards its own {@code repository} argument via {@link #requireRepository}; a
     * missing domain would otherwise get silently baked into the composite key as the literal
     * string "null" and surface as a misleading "Repository not found" instead of a proper
     * validation error.
     */
    private static void requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw validation(fieldName + " is required.");
        }
    }

    private static void validateDomainName(String domain) {
        if (domain == null || !DOMAIN_NAME.matcher(domain).matches()) {
            throw validation("domain must be 2-50 characters and match [a-z][a-z0-9-]*[a-z0-9].");
        }
    }

    private static void validateRepositoryName(String repository) {
        if (repository == null || !REPOSITORY_NAME.matcher(repository).matches()) {
            throw validation("repository must be 2-100 characters and match [A-Za-z0-9][A-Za-z0-9._-]*.");
        }
    }

    private static Map<String, String> validateTags(Map<String, String> newTags, Map<String, String> existing,
                                                      String resourceId, String resourceType) {
        Map<String, String> merged = new LinkedHashMap<>(existing);
        if (newTags == null) {
            return merged;
        }
        newTags.forEach((k, v) -> {
            if (k == null || k.isBlank() || k.length() > 128 || k.startsWith("aws:")) {
                throw validation("Tag key '" + k + "' is invalid.");
            }
            if (v == null || v.length() > 256) {
                throw validation("Tag value for key '" + k + "' is invalid.");
            }
            merged.put(k, v);
        });
        if (merged.size() > 200) {
            throw new AwsException("ServiceQuotaExceededException",
                    "The maximum number of tags (200) for this resource has been exceeded.", 402,
                    resourceFields(resourceId, resourceType));
        }
        return merged;
    }

    private static void validatePackageToken(String field, String value) {
        if (!isValidPackageToken(value)) {
            throw validation(field + " must be 1-255 characters with no '#', '/', or whitespace.");
        }
    }

    /**
     * The non-throwing form of {@link #validatePackageToken}, for a caller like
     * {@link #recordContainerBackedAssetBytes} or {@link #recordPublishedPackageVersionReadme}
     * that takes a namespace/package/version straight from a wire protocol rather than the JSON
     * API's own validated request fields, and must skip a value that fails this rather than throw:
     * the real write it guards already succeeded against a live sidecar by the time it runs, so
     * rejecting it here would turn that success into a client-visible error over what is only
     * best-effort bookkeeping.
     */
    private static boolean isValidPackageToken(String value) {
        return value != null && !value.isEmpty() && value.length() <= 255 && PACKAGE_TOKEN.matcher(value).matches();
    }

    /**
     * The format/package/namespace coordinate validation shared by every package-level operation
     * that takes them. {@code action} is a present-participle phrase ("describing", "setting the
     * origin configuration of") substituted into the one message that otherwise differs per caller.
     *
     * <p>The namespace rule is the API reference's own namespace parameter doc for these actions:
     * "The namespace is required when requesting packages of the following formats: Maven, Swift,
     * generic." pypi, nuget, ruby, and cargo packages have no namespace at all, so a supplied one
     * can never be real; echoing it back in a response would misrepresent a package that way.
     */
    private static void validatePackageCoordinates(String format, String namespace, String packageName,
                                                     String action) {
        if (format == null || !PACKAGE_FORMATS.contains(format)) {
            throw validation("format must be one of " + PACKAGE_FORMATS + ".");
        }
        validatePackageToken("package", packageName);
        if (namespace != null) {
            validatePackageToken("namespace", namespace);
        }
        if (("maven".equals(format) || "generic".equals(format)) && (namespace == null || namespace.isBlank())) {
            throw validation("namespace is required when " + action + " a " + format + " package.");
        }
        if (("pypi".equals(format) || "nuget".equals(format) || "cargo".equals(format)) && namespace != null) {
            throw validation(format + " packages do not have a namespace.");
        }
    }

    private static void validateAssetName(String assetName) {
        if (assetName == null || assetName.isEmpty() || assetName.length() > 255
                || !ASSET_NAME.matcher(assetName).matches()) {
            throw validation("asset must be 1-255 characters with no control characters.");
        }
    }

    // ----------------------------------------------------------- asset bytes

    /**
     * {@code true} when the existing backing bytes actually hash to {@code expectedSha256}, so an
     * idempotent retry can safely skip rewriting them; {@code false} when the file is missing,
     * unreadable, or its real content doesn't match, meaning a repair write is still needed. For
     * disk-backed storage this streams the file in fixed-size chunks rather than loading it whole:
     * the caller's own upload is already fully resident in memory, so verifying a large existing
     * asset this way costs no second full copy the way loading it to compare would. Deliberately
     * separate from {@link #contentMatchesExisting}, which only compares persisted metadata and
     * never touches disk: that is enough to reject a genuinely different republish outright, but
     * not enough to know the disk file backing a *matching* one hasn't been corrupted or gone
     * missing independently of Floci, which only actually reading it back can confirm.
     */
    private boolean existingFileMatches(String owner, String packageVersionKey, String assetName,
                                         String expectedSha256) {
        if (inMemory) {
            byte[] existing = memoryAssetStore.get(assetStoreKey(owner, packageVersionKey, assetName));
            return existing != null && expectedSha256.equalsIgnoreCase(Digests.sha256Hex(existing));
        }
        Path filePath = resolveAssetPath(owner, packageVersionKey, assetName);
        try (InputStream in = Files.newInputStream(filePath)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
            return expectedSha256.equalsIgnoreCase(SigV4RequestValidator.hexEncode(digest.digest()));
        } catch (NoSuchFileException expected) {
            // Routine, not diagnostically interesting: the metadata already confirmed this asset
            // exists (the only way this method gets called), so a missing file here means something
            // touched the asset store directly without going through Floci, e.g. a partial restore
            // that skipped it. That is exactly the case this method's caller repairs, not a real
            // failure worth a log line.
            return false;
        } catch (IOException e) {
            // Unlike a missing file, any other I/O error reading an existing file is unexpected and
            // worth keeping a record of, even though the safe response is still the same: a repair
            // write, not a thrown exception that would turn an otherwise-successful idempotent
            // retry into one.
            LOG.warnv(e, "Could not verify existing CodeArtifact asset file {0}: {1}", filePath, e.getMessage());
            return false;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM does not support SHA-256", e);
        }
    }

    private void writeAssetContent(String owner, String packageVersionKey, String assetName, byte[] content) {
        if (inMemory) {
            memoryAssetStore.put(assetStoreKey(owner, packageVersionKey, assetName), content);
            return;
        }
        Path filePath = resolveAssetPath(owner, packageVersionKey, assetName);
        try {
            Files.createDirectories(filePath.getParent());
            Path tmp = filePath.resolveSibling(filePath.getFileName() + ".tmp-" + UUID.randomUUID());
            try {
                Files.write(tmp, content);
                moveIntoPlace(tmp, filePath);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write CodeArtifact asset file: " + filePath, e);
        }
    }

    /**
     * {@link #writeAssetContent(String, String, String, byte[])}'s own streamed sibling: {@code
     * stagedContent} already holds the asset's full bytes on disk (written by {@link
     * #stageAssetBody}), so the disk-mode path is a plain atomic move into place rather than a
     * second full write, the one real saving streaming a large upload is for, versus buffering
     * it into a {@code byte[]} first and writing that out the way the method above still does for
     * small, already-resident content. {@code inMemory} test mode has no file to move, so it reads
     * the (necessarily small, test-fixture-sized) staged file back into a {@code byte[]} and
     * reuses the exact same map-based store the byte[] overload does.
     */
    private void writeAssetContent(String owner, String packageVersionKey, String assetName, Path stagedContent) {
        if (inMemory) {
            try {
                writeAssetContent(owner, packageVersionKey, assetName, Files.readAllBytes(stagedContent));
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to read staged CodeArtifact asset body: "
                        + stagedContent, e);
            }
            return;
        }
        Path filePath = resolveAssetPath(owner, packageVersionKey, assetName);
        try {
            Files.createDirectories(filePath.getParent());
            moveIntoPlace(stagedContent, filePath);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write CodeArtifact asset file: " + filePath, e);
        }
    }

    private static void moveIntoPlace(Path source, Path destination) throws IOException {
        try {
            Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Writes a streamed asset upload to a new file under a staging directory and returns it, the
     * CodeArtifact sibling of {@code S3Service#stageBody}: an upload larger than a {@code byte[]}
     * can ever hold (~2 GiB) needs somewhere real to land before anything else: hashing,
     * forwarding to a sidecar, an idempotency compare, can all happen against it. The caller owns
     * deleting the returned file exactly once, on every exit path (written into place, discarded
     * as an idempotent no-op, rejected for being too large, or failed outright); it is never
     * deleted automatically just by virtue of being staged.
     */
    Path stageAssetBody(InputStream body) {
        Path staged;
        try {
            if (inMemory) {
                // inMemory test mode constructs this service with no real asset directory on
                // disk at all (nothing backs the asset store itself in that mode): the JVM's own
                // default temp directory is the only place to stage a streamed body, and it is
                // never moved into assetRoot in this mode anyway, just read back into a byte[]
                // for the in-memory map (see writeAssetContent(..., Path)).
                staged = Files.createTempFile("codeartifact-asset-", ".incoming");
            } else {
                // Staged under assetRoot itself, not the JVM's default temp directory: the real
                // write path below (writeAssetContent(..., Path) -> moveIntoPlace) needs source
                // and destination on the same filesystem for its ATOMIC_MOVE to actually be
                // atomic, rather than silently falling back to a copy+delete the moment assetRoot
                // happens to sit on a different mount than the default temp directory, which
                // would double the disk I/O for every large asset this streams.
                Path incoming = assetRoot.resolve(".incoming");
                Files.createDirectories(incoming);
                staged = Files.createTempFile(incoming, "codeartifact-asset-", ".incoming");
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to create a staging file for a CodeArtifact asset upload", e);
        }
        try {
            Files.copy(body, staged, StandardCopyOption.REPLACE_EXISTING);
            return staged;
        } catch (IOException e) {
            deleteQuietlyStaged(staged);
            throw new UncheckedIOException("Failed to stage a CodeArtifact asset upload", e);
        } catch (RuntimeException e) {
            deleteQuietlyStaged(staged);
            throw e;
        }
    }

    private void deleteQuietlyStaged(Path staged) {
        deleteStagedAssetBody(staged);
    }

    /**
     * Every controller that calls {@link #stageAssetBody} owns deleting the file it gets back
     * exactly once, on every exit path. This is the one place that deletion happens, so a
     * controller's own {@code finally} block never needs to hand-roll the same
     * log-and-swallow-{@code IOException} logic four times over.
     */
    void deleteStagedAssetBody(Path staged) {
        try {
            Files.deleteIfExists(staged);
        } catch (IOException e) {
            LOG.warnv(e, "Could not delete a staged CodeArtifact asset upload at {0}", staged);
        }
    }

    private byte[] readAssetContent(String owner, String packageVersionKey, String assetName) {
        if (inMemory) {
            byte[] content = memoryAssetStore.get(assetStoreKey(owner, packageVersionKey, assetName));
            return content != null ? content : new byte[0];
        }
        Path filePath = resolveAssetPath(owner, packageVersionKey, assetName);
        try {
            return Files.readAllBytes(filePath);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read CodeArtifact asset file: " + filePath, e);
        }
    }

    /** {@link #readAssetContent}'s streamed sibling, for an asset too large to hold as one {@code byte[]}. */
    private InputStream openAssetContent(String owner, String packageVersionKey, String assetName) {
        if (inMemory) {
            byte[] content = memoryAssetStore.get(assetStoreKey(owner, packageVersionKey, assetName));
            return new ByteArrayInputStream(content != null ? content : new byte[0]);
        }
        Path filePath = resolveAssetPath(owner, packageVersionKey, assetName);
        try {
            return Files.newInputStream(filePath);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read CodeArtifact asset file: " + filePath, e);
        }
    }

    private static String assetStoreKey(String owner, String packageVersionKey, String assetName) {
        return owner + "::" + packageVersionKey + "::" + assetName;
    }

    /**
     * Both path segments are SHA-256 hex digests, never the raw names: an asset name may contain
     * '/', '.', '..' or run long, and the version key can exceed a filesystem's filename limit, so
     * using either directly would let distinct legal names collide or fail. Digests are fixed
     * length, path-safe, and cannot escape the directory.
     */
    private Path resolveAssetPath(String owner, String packageVersionKey, String assetName) {
        return assetRoot.resolve(owner)
                .resolve(Digests.sha256Hex(packageVersionKey.getBytes(StandardCharsets.UTF_8)))
                .resolve(Digests.sha256Hex(assetName.getBytes(StandardCharsets.UTF_8)));
    }

    private void deleteAssetRoot() {
        if (!Files.isDirectory(assetRoot)) {
            return;
        }
        try {
            FileTrees.delete(assetRoot);
        } catch (IOException e) {
            LOG.errorv(e, "Failed to reset CodeArtifact asset storage under {0}", assetRoot);
        }
    }

    private static boolean parseBoolean(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        if ("true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value)) {
            return Boolean.parseBoolean(value);
        }
        throw validation("unfinished must be 'true' or 'false'.");
    }

    /**
     * Rejects with {@code ConflictException} when {@code existingAsset}'s stored SHA-256 differs
     * from the new upload's. Compares against the asset's own persisted {@code hashes} map rather
     * than its bytes: unlike {@code PackageAsset.content} (which is {@code @JsonIgnore} and empty
     * after a reload from persisted storage), the hash survives normally, so this needs no disk
     * read, no in-memory-store lookup, and no missing-backing-file special case at all, since a
     * hash never "goes missing" the way a file can.
     *
     * <p>Returns {@code true} only on a confirmed exact match, letting a caller treat that case as
     * a genuine no-op; {@code false} when there's no stored hash to compare against (defensive:
     * every asset gets one computed at publish time, so not a path any real request reaches).
     */
    private static boolean contentMatchesExisting(PackageAsset existingAsset, String assetName, String version,
                                                   String packageName, String actualSha256) {
        String existingSha256 = existingAsset.getHashes().get("SHA-256");
        if (existingSha256 == null) {
            return false;
        }
        if (!existingSha256.equalsIgnoreCase(actualSha256)) {
            throw conflict("Asset '" + assetName + "' already exists for package version '" + version
                    + "' of package '" + packageName + "' with different content.", assetName, "asset");
        }
        return true;
    }

    private static Map<String, String> computeHashes(byte[] content) {
        Map<String, String> hashes = new LinkedHashMap<>();
        for (String algorithm : ASSET_HASH_ALGORITHMS) {
            hashes.put(algorithm, SigV4RequestValidator.hexEncode(digest(algorithm, content)));
        }
        return hashes;
    }

    private static byte[] digest(String algorithm, byte[] content) {
        try {
            return MessageDigest.getInstance(algorithm).digest(content);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM does not support " + algorithm, e);
        }
    }

    private static String domainKey(String region, String domain) {
        return region + "::" + domain;
    }

    private static String repositoryKey(String region, String domain, String repository) {
        return region + "::" + domain + "::" + repository;
    }

    private static String repositoryFormatKey(String region, String domain, String repository, String format) {
        return repositoryKey(region, domain, repository) + "::" + format;
    }

    private static String packageVersionKey(String region, String domain, String repository, String format,
                                             String namespace, String packageName, String version) {
        return region + "::" + domain + "::" + repository + "::" + format + "::"
                + escapeKeySegment(namespace) + "::" + escapeKeySegment(packageName) + "::"
                + escapeKeySegment(version);
    }

    private static String packageKey(String region, String domain, String repository, String format,
                                      String namespace, String packageName) {
        return region + "::" + domain + "::" + repository + "::" + format + "::"
                + escapeKeySegment(namespace) + "::" + escapeKeySegment(packageName);
    }

    /**
     * {@code escapeKeySegment} applies here too: {@code PackageGroupPattern}'s own wire regex
     * ({@code [^\p{C}\p{IsWhitespace}]+}) does not forbid {@code :} or {@code #}, unlike
     * {@link #PACKAGE_TOKEN}, so a pattern containing {@code ::} or a literal {@code #} could
     * otherwise collide with this store's own {@code ::}-joined key separator, or with this
     * method's own escape introducer (see that method's own javadoc for why escaping {@code #}
     * too keeps this safe).
     */
    private static String packageGroupKey(String region, String domain, String pattern) {
        return region + "::" + domain + "::" + escapeKeySegment(pattern);
    }

    /**
     * Escapes a namespace/package/version segment, or a package-group pattern, before it goes
     * into a {@code ::}-joined storage key. {@code region}/{@code domain}/{@code repository}/
     * {@code format} never need this: they're each validated against a pattern that already
     * excludes {@code :}. Namespace, package name, and version are different: {@link
     * #PACKAGE_TOKEN} only excludes {@code #}, {@code /}, and whitespace, so {@code ::} itself is
     * a legal character sequence in any of them. Without escaping, namespace {@code "a::b"} +
     * package {@code "c"} and namespace {@code "a"} + package {@code "b::c"} join to the
     * identical key, so one package's stored origin configuration (or published version) silently
     * answers for the other. A package-group pattern (see {@link #packageGroupKey}) is looser
     * still: unlike a namespace/package/version, its own wire pattern permits a literal {@code #}
     * or {@code :} outright.
     *
     * <p>{@code #} is the escape introducer, not {@code \}: every {@code \} becomes {@code #b},
     * every {@code :} becomes {@code #c}, and every literal {@code #} becomes {@code #h} (escaping
     * the introducer itself, not just the two characters it was first added for). Raised by
     * Qodo's review of this PR: before this, a literal {@code #} passed through unescaped, so
     * pattern {@code /npm//#c$} (literal {@code #} then {@code c}) and pattern {@code /npm//:$}
     * (a literal {@code :}, escaped to {@code #c}) produced the identical key. Escaping every
     * literal {@code #} as well means a bare {@code #} can never appear in this method's output
     * except as the first character of one of its own three two-character escape sequences, which
     * keeps every output injective: no two distinct inputs can ever produce the same escaped
     * string. For namespace/package/version, this is a pure no-op change: {@link #PACKAGE_TOKEN}
     * already forbids {@code #} there, so no existing stored key built from one of those segments
     * can contain a literal {@code #} for this to newly escape, and the output for every such
     * segment is byte-identical to what this method returned before.
     */
    private static String escapeKeySegment(String value) {
        if (value == null) {
            return "";
        }
        if (value.indexOf(':') < 0 && value.indexOf('\\') < 0 && value.indexOf('#') < 0) {
            return value;
        }
        StringBuilder escaped = new StringBuilder(value.length() + 4);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\') {
                escaped.append("#b");
            } else if (c == ':') {
                escaped.append("#c");
            } else if (c == '#') {
                escaped.append("#h");
            } else {
                escaped.append(c);
            }
        }
        return escaped.toString();
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    private static AwsException conflict(String message, String resourceId, String resourceType) {
        return new AwsException("ConflictException", message, 409, resourceFields(resourceId, resourceType));
    }

    private static AwsException notFound(String message, String resourceId, String resourceType) {
        return new AwsException("ResourceNotFoundException", message, 404, resourceFields(resourceId, resourceType));
    }

    /**
     * {@link Map#of} rejects null values outright, but a resourceId can legitimately be
     * unknown at the point an error is raised; omit it rather than let that turn into an NPE
     * that replaces a clean 4xx with a 500.
     */
    private static Map<String, Object> resourceFields(String resourceId, String resourceType) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("resourceType", resourceType);
        if (resourceId != null) {
            fields.put("resourceId", resourceId);
        }
        return fields;
    }
}
