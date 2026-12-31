package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.FileTrees;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.MemoryRunDirectory;
import io.floci.aws.services.lambda.model.LambdaLayerVersion;
import io.floci.aws.services.lambda.zip.DeploymentPackage;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.aws.services.s3.S3Service;
import io.floci.core.storage.StorageSettings;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Business logic for Lambda Layer management.
 */
@ApplicationScoped
public class LambdaLayerService {

    private static final Logger LOG = Logger.getLogger(LambdaLayerService.class);

    /**
     * Arn constraint GetLayerVersionByArn enforces. Taken from the live service's own
     * ValidationException rather than the API reference, which publishes a laxer pattern and
     * omits the AWS-managed {@code awslayer} form entirely.
     */
    private static final String LAYER_VERSION_ARN_PATTERN =
            "((arn:(aws[a-zA-Z-]*)?:lambda:(eusc-)?[a-z]{2}((-gov)|(-iso([a-z]?)))?-[a-z]+-\\d{1}"
                    + ":\\d{12}:layer:[a-zA-Z0-9-_]+:[0-9]+)"
                    + "|(arn:[a-zA-Z0-9-]+:lambda:::awslayer:[a-zA-Z0-9-_]+))";
    private static final Pattern LAYER_VERSION_ARN = Pattern.compile(LAYER_VERSION_ARN_PATTERN);
    private static final int MAX_LAYER_VERSION_ARN_LENGTH = 140;
    private static final int MAX_ITEMS_LIMIT = 50;

    /** Signs pagination markers for both layer listing operations. */
    private final SignedMarkers markers = new SignedMarkers();

    private static final List<String> COMPATIBLE_ARCHITECTURES = List.of("x86_64", "arm64");

    /**
     * Runtime identifiers accepted for CompatibleRuntime, taken from the live service's own
     * ValidationException rather than the API reference: it accepts values the reference omits
     * (java8.al2023, java17.al2023, python3.15, nodejs26.x, the greengrass runtime ARNs) and
     * rejects everything else, case-sensitively. Rendered into the error message as-is, so the
     * order is fixed here; the live service's own ordering varies between responses.
     */
    private static final List<String> COMPATIBLE_RUNTIMES = List.of(
            "nodejs", "nodejs4.3", "nodejs4.3-edge", "nodejs6.10", "nodejs8.9", "nodejs8.10",
            "nodejs8.x", "nodejs10.x", "nodejs12.x", "nodejs14.x", "nodejs16.x", "nodejs18.x",
            "nodejs20.x", "nodejs22.x", "nodejs24.x", "nodejs26.x",
            "java8", "java8.al2", "java8.al2023", "java11", "java11.al2023", "java17",
            "java17.al2023", "java21", "java25",
            "python2.7", "python2.7-greengrass", "python3.4", "python3.6", "python3.7",
            "python3.8", "python3.9", "python3.10", "python3.11", "python3.12", "python3.13",
            "python3.14", "python3.15",
            "dotnetcore1.0", "dotnetcore2.0", "dotnetcore2.1", "dotnetcore3.1", "dotnet6",
            "dotnet8", "dotnet10",
            "ruby2.5", "ruby2.6", "ruby2.7", "ruby3.2", "ruby3.3", "ruby3.4", "ruby4.0",
            "go1.x", "go1.9", "provided", "provided.al2", "provided.al2023",
            "byol", "custom", "nasa",
            "arn:aws:greengrass:::runtime/function/executable", // partition-literal: the Runtime enum lists these three ids verbatim
            "arn:aws-cn:greengrass:::runtime/function/executable", // partition-literal: the Runtime enum lists these three ids verbatim
            "arn:aws-us-gov:greengrass:::runtime/function/executable"); // partition-literal: the Runtime enum lists these three ids verbatim

    private final LambdaLayerStore layerStore;
    /** The lock of each layer version, keyed by its ARN ({@link #versionLock}). */
    private final Map<String, Object> versionLocks = new ConcurrentHashMap<>();
    private final ZipExtractor zipExtractor;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final S3Service s3Service;
    /** Whether the layers' records are in memory. */
    private final boolean inMemory;

    @Inject
    public LambdaLayerService(LambdaLayerStore layerStore,
                              ZipExtractor zipExtractor,
                              EmulatorConfig config,
                              RegionResolver regionResolver,
                              S3Service s3Service,
                              ServiceConfigAccess serviceConfigAccess) {
        this.layerStore = layerStore;
        this.zipExtractor = zipExtractor;
        this.config = config;
        this.regionResolver = regionResolver;
        this.s3Service = s3Service;
        this.inMemory = StorageSettings.MEMORY.equals(serviceConfigAccess.storageMode("lambda"));
    }

    /** The caller's stored layer version a layer version ARN selects; empty for another ARN or no such version. */
    public Optional<String> storedLayerVersionArn(String arn) {
        if (!LAYER_VERSION_ARN.matcher(arn).matches()) {
            return Optional.empty();
        }
        LambdaLayerVersion layer = resolveLayerByArn(arn);
        return layer == null ? Optional.empty() : Optional.of(layer.getLayerVersionArn());
    }

    /**
     * Publishes a new layer version. Each call with the same layer name creates a new version.
     */
    @SuppressWarnings("unchecked")
    public LambdaLayerVersion publishLayerVersion(String region, String layerName, Map<String, Object> request) {
        if (layerName == null || layerName.isBlank()) {
            throw new AwsException("InvalidParameterValueException", "LayerName is required", 400);
        }

        Map<String, Object> content = (Map<String, Object>) request.get("Content");
        if (content == null) {
            throw new AwsException("InvalidParameterValueException", "Content is required", 400);
        }

        String description = (String) request.get("Description");
        String licenseInfo = (String) request.get("LicenseInfo");
        LambdaService.validateMaxLength(licenseInfo, "licenseInfo", 512);

        LambdaService.validateEnumList(request.get("CompatibleRuntimes"), "compatibleRuntimes",
                LambdaService.RUNTIME_VALUES, 15);
        LambdaService.validateEnumList(request.get("CompatibleArchitectures"), "compatibleArchitectures",
                LambdaService.ARCHITECTURE_VALUES, 2);
        List<String> compatibleRuntimes = request.get("CompatibleRuntimes") instanceof List
                ? (List<String>) request.get("CompatibleRuntimes") : null;
        List<String> compatibleArchitectures = request.get("CompatibleArchitectures") instanceof List
                ? (List<String>) request.get("CompatibleArchitectures") : null;

        // Resolve the zip content
        try (DeploymentPackage zip = resolveLayerContent(content, layersRoot())) {
            if (content.get("ZipFile") != null
                    && zip.size() > ZipExtractor.DIRECT_UPLOAD_MAX_COMPRESSED_BYTES) {
                throw new AwsException("RequestEntityTooLargeException",
                        "Request must be smaller than 52428800 bytes.", 413);
            }

            String accountId = regionResolver.getAccountId();

            // Determine the next version number
            long nextVersion = layerStore.getLatestVersion(region, layerName) + 1;

            // Extract the layer zip to disk
            Path layerPath = getLayerCodePath(accountId, region, layerName, nextVersion);
            try {
                zip.extractTo(zipExtractor, layerPath, configuredZipMaxEntries(), null);
            } catch (IOException e) {
                throw new AwsException("InvalidParameterValueException",
                        "Failed to extract layer archive: " + e.getMessage(), 400);
            }

            // Compute SHA-256
            String codeSha256 = zip.sha256();

            // Build the layer version
            String layerArn = AwsArnUtils.Arn.of("lambda", region, accountId, "layer:" + layerName).toString();
            String layerVersionArn = layerArn + ":" + nextVersion;

            LambdaLayerVersion layerVersion = new LambdaLayerVersion();
            layerVersion.setLayerName(layerName);
            layerVersion.setLayerArn(layerArn);
            layerVersion.setLayerVersionArn(layerVersionArn);
            layerVersion.setVersion(nextVersion);
            layerVersion.setDescription(description);
            layerVersion.setLicenseInfo(licenseInfo);
            layerVersion.setCompatibleRuntimes(compatibleRuntimes != null ? new ArrayList<>(compatibleRuntimes) : null);
            layerVersion.setCompatibleArchitectures(compatibleArchitectures != null ? new ArrayList<>(compatibleArchitectures) : null);
            layerVersion.setCreatedDate(DateTimeFormatter.ISO_INSTANT.format(Instant.now().atOffset(ZoneOffset.UTC)));
            layerVersion.setCodeSizeBytes(zip.size());
            layerVersion.setCodeSha256(codeSha256);
            layerVersion.setCodeLocalPath(layerPath.toAbsolutePath().normalize().toString());

            // Store the archive before persisting the version so a load-bearing store failure
            // (kubernetes executor) fails the publish instead of leaving a version pods cannot use.
            boolean stored = storeLayerArchive(region, accountId, layerName, nextVersion, zip);
            if (!stored && LambdaService.requiresStoredTasksObject(config)) {
                throw new AwsException("ServiceException",
                        "Could not store the layer archive for '" + layerName + "' v" + nextVersion
                                + " in Floci's S3, which the kubernetes Lambda executor needs. The "
                                + "layer version was not published.", 500);
            }
            layerVersion.setArchiveStored(stored);
            layerStore.save(region, layerVersion);
            LOG.infov("Published layer version: {0} v{1} in region {2}", layerName, nextVersion, region);
            return layerVersion;
        }
    }

    private int configuredZipMaxEntries() {
        int configured = config.services().lambda().zipMaxEntries();
        if (configured < 1) {
            LOG.warnv("Ignoring invalid Lambda ZIP entry limit {0}; using {1}",
                    configured, ZipExtractor.DEFAULT_MAX_ENTRIES);
            return ZipExtractor.DEFAULT_MAX_ENTRIES;
        }
        return configured;
    }

    /**
     * Keeps the exact layer archive in Floci's S3 so GetLayerVersion can serve a real
     * Content.Location and the kubernetes executor's init container can download it.
     * Best-effort unless the active Lambda executor requires stored tasks-bucket objects.
     */
    private boolean storeLayerArchive(String region, String accountId, String layerName,
                                      long version, DeploymentPackage zip) {
        return LambdaService.putTasksObjectQuietly(s3Service, region,
                LambdaService.layerObjectKey(accountId, layerName, version), zip,
                "layer archive for " + layerName + " v" + version);
    }

    /**
     * Returns information about a specific layer version.
     */
    public LambdaLayerVersion getLayerVersion(String region, String layerName, long versionNumber) {
        if (AwsArnUtils.looksLikeArn(layerName)) {
            return getLayerVersionByArn(layerName + ":" + versionNumber);
        }
        return layerStore.get(region, layerName, versionNumber)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Layer version " + versionNumber + " for layer " + layerName + " not found.", 404));
    }

    /**
     * Lists the versions of a layer, honouring the documented CompatibleRuntime,
     * CompatibleArchitecture, MaxItems and Marker parameters. An unknown layer name is an
     * empty page, not a 404 — the live service answers 200 for a layer that never existed.
     */
    public PaginatedResult<LambdaLayerVersion> listLayerVersions(String region, String layerName,
                                                                 String compatibleRuntime,
                                                                 String compatibleArchitecture,
                                                                 String maxItems, String marker) {
        Integer limit = validateListParameters(maxItems, compatibleRuntime, compatibleArchitecture);
        List<LambdaLayerVersion> versions = layerStore.listVersions(region, layerName).stream()
                .filter(lv -> matchesFilters(lv, compatibleRuntime, compatibleArchitecture))
                .toList();
        // Zero-padded so the cursor's string ordering matches the numeric version ordering.
        return LambdaPagination.paginate(versions, lv -> String.format("%019d", lv.getVersion()),
                limit, MAX_ITEMS_LIMIT, marker, markers, "");
    }

    /**
     * Lists the layers in a region, honouring the same four parameters. Under a filter,
     * LatestMatchingVersion is the newest version that matches rather than the newest overall,
     * and a layer with no matching version drops out of the list entirely.
     */
    public PaginatedResult<LambdaLayerVersion> listLayers(String region, String compatibleRuntime,
                                                          String compatibleArchitecture,
                                                          String maxItems, String marker) {
        Integer limit = validateListParameters(maxItems, compatibleRuntime, compatibleArchitecture);
        List<LambdaLayerVersion> latestMatching = layerStore.listAllVersions(region).stream()
                .filter(lv -> matchesFilters(lv, compatibleRuntime, compatibleArchitecture))
                .collect(Collectors.groupingBy(LambdaLayerVersion::getLayerName))
                .values().stream()
                .map(versions -> versions.stream()
                        .max(Comparator.comparingLong(LambdaLayerVersion::getVersion))
                        .orElseThrow())
                .sorted(Comparator.comparing(LambdaLayerVersion::getLayerName))
                .toList();
        return LambdaPagination.paginate(latestMatching, LambdaLayerVersion::getLayerName,
                limit, MAX_ITEMS_LIMIT, marker, markers, "");
    }

    /**
     * A layer version matches a filter only by listing the value explicitly: one published
     * without CompatibleArchitectures is absent from both x86_64 and arm64 results rather than
     * defaulting to x86_64 the way a function's Architectures does.
     */
    private static boolean matchesFilters(LambdaLayerVersion lv, String compatibleRuntime,
                                          String compatibleArchitecture) {
        if (compatibleRuntime != null) {
            List<String> runtimes = lv.getCompatibleRuntimes();
            if (runtimes == null || !runtimes.contains(compatibleRuntime)) {
                return false;
            }
        }
        if (compatibleArchitecture != null) {
            List<String> architectures = lv.getCompatibleArchitectures();
            if (architectures == null || !architectures.contains(compatibleArchitecture)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Validates the three parseable list parameters and returns the effective MaxItems.
     *
     * <p>Mirrors the live service's ordering, measured rather than documented: a MaxItems that
     * is not an integer is a SerializationException that short-circuits everything else, while
     * range and enum failures accumulate into one ValidationException in a fixed member order
     * (maxItems, compatibleRuntime, compatibleArchitecture) regardless of query-string order.
     * An empty MaxItems is treated as omitted; a blank one is not.
     */
    private static Integer validateListParameters(String maxItems, String compatibleRuntime,
                                                  String compatibleArchitecture) {
        List<String> errors = new ArrayList<>();
        Integer parsed = LambdaPagination.parseMaxItems(maxItems, MAX_ITEMS_LIMIT, errors);
        if (compatibleRuntime != null && !COMPATIBLE_RUNTIMES.contains(compatibleRuntime)) {
            errors.add(constraintFailure(compatibleRuntime, "compatibleRuntime",
                    "Member must satisfy enum value set: " + COMPATIBLE_RUNTIMES));
        }
        if (compatibleArchitecture != null
                && !COMPATIBLE_ARCHITECTURES.contains(compatibleArchitecture)) {
            errors.add(constraintFailure(compatibleArchitecture, "compatibleArchitecture",
                    "Member must satisfy enum value set: " + COMPATIBLE_ARCHITECTURES));
        }
        if (!errors.isEmpty()) {
            throw SmithyValidationErrors.validationException(errors);
        }
        return parsed;
    }

    private static String constraintFailure(String value, String member, String requirement) {
        return "Value '" + value + "' at '" + member + "' failed to satisfy constraint: "
                + requirement;
    }

    /**
     * The lock a layer version's deletion and the changes and reads of its resource-based policy
     * ({@link LambdaLayerPolicyService}) share: a permission added while the version is deleted cannot save it back,
     * and a policy is read with the revision it was written with.
     */
    public Object versionLock(String layerVersionArn) {
        return versionLocks.computeIfAbsent(layerVersionArn, key -> new Object());
    }

    /**
     * Deletes a specific layer version, holding its lock ({@link #versionLock}) while it goes.
     */
    public void deleteLayerVersion(String region, String layerName, long versionNumber) {
        LambdaLayerVersion lv = AwsArnUtils.looksLikeArn(layerName)
                ? findLayerVersionByArn(layerName + ":" + versionNumber)
                : layerStore.get(region, layerName, versionNumber).orElse(null);
        if (lv == null) {
            // AWS returns 204 even if the layer version doesn't exist
            return;
        }
        String layerRegion = AwsArnUtils.parse(lv.getLayerVersionArn()).region();
        synchronized (versionLock(lv.getLayerVersionArn())) {
            // Delete the extracted code from disk
            if (lv.getCodeLocalPath() != null) {
                Path codePath = Path.of(lv.getCodeLocalPath()).toAbsolutePath().normalize();
                // In memory mode a seeded record names what another run kept.
                if (!inMemory || codePath.startsWith(layersRoot().toAbsolutePath().normalize())) {
                    deleteDirectory(codePath);
                }
            }

            layerStore.delete(layerRegion, lv.getLayerName(), versionNumber);
            deleteLayerArchive(layerRegion, lv);
        }
        LOG.infov("Deleted layer version: {0} v{1} in region {2}", lv.getLayerName(), versionNumber, layerRegion);
    }

    private void deleteLayerArchive(String region, LambdaLayerVersion lv) {
        if (s3Service == null) {
            return;
        }
        try {
            String account = AwsArnUtils.accountOrDefault(lv.getLayerVersionArn(), "000000000000");
            s3Service.deleteObject(LambdaService.tasksBucketName(region),
                    LambdaService.layerObjectKey(account, lv.getLayerName(), lv.getVersion()));
        } catch (Exception e) {
            LOG.debugv("Could not delete stored layer archive for {0} v{1}: {2}",
                    lv.getLayerName(), lv.getVersion(), e.getMessage());
        }
    }

    /**
     * GetLayerVersionByArn. Arn is validated before lookup, so a malformed value is a 400
     * ValidationException and a well-formed but absent one a 404 — both as the live service
     * answers them.
     */
    public LambdaLayerVersion getLayerVersionByArn(String layerVersionArn) {
        LambdaLayerVersion lv = findLayerVersionByArn(layerVersionArn);
        if (lv == null) {
            throw new AwsException("ResourceNotFoundException",
                    "The resource you requested does not exist.", 404);
        }
        return lv;
    }

    private LambdaLayerVersion findLayerVersionByArn(String layerVersionArn) {
        if (layerVersionArn == null || layerVersionArn.isEmpty()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("arn"));
        }
        if (layerVersionArn.length() > MAX_LAYER_VERSION_ARN_LENGTH
                || !LAYER_VERSION_ARN.matcher(layerVersionArn).matches()) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + layerVersionArn + "' at 'arn' failed to satisfy"
                            + " constraint: Member must satisfy regular expression pattern: "
                            + LAYER_VERSION_ARN_PATTERN);
        }
        // The live service rejects a layer from another partition outright, and with a different
        // error than an unresolvable ARN, so this precedes the lookup.
        if (AwsArnUtils.isForeignPartition(AwsArnUtils.parse(layerVersionArn), regionResolver.getPartition())) {
            throw new AwsException("InvalidParameterValueException",
                    "Invalid layer version " + layerVersionArn, 400);
        }
        // A foreign account is a miss rather than a substitution: resolveLayerByArn scopes the
        // lookup to the caller's own account. This is where cross-account sharing would hook in
        // if layer permissions were ever implemented.
        return resolveLayerByArn(layerVersionArn);
    }

    /**
     * Resolves a layer version ARN to its local code path.
     * Used by the container launcher to copy layer content into /opt.
     */
    public LambdaLayerVersion resolveLayerByArn(String layerVersionArn) {
        // ARN format: arn:aws:lambda:{region}:{account}:layer:{name}:{version}
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(layerVersionArn);
        } catch (IllegalArgumentException e) {
            return null;
        }
        String[] resourceParts = arn.resource().split(":");
        if (resourceParts.length < 3 || !"layer".equals(resourceParts[0])) {
            return null;
        }
        if (isForeignLayerArn(arn)) {
            return null;
        }
        String region = arn.region();
        String layerName = resourceParts[1];
        long version;
        try {
            version = Long.parseLong(resourceParts[2]);
        } catch (NumberFormatException e) {
            return null;
        }
        return layerStore.get(region, layerName, version).orElse(null);
    }

    /**
     * Resolves initialization input against the stored function's scope. Provisioned workers
     * run outside a request; the ambient account must not select another account's layer.
     * Cross-account sharing remains unsupported.
     */
    public LambdaLayerVersion resolveLayerByArnForAccount(
            String layerVersionArn, String accountId, String functionRegion) {
        AwsArnUtils.Arn arn = parseLayerVersionArn(layerVersionArn);
        if (arn == null || accountId == null || accountId.isBlank()
                || functionRegion == null || functionRegion.isBlank()
                || !"lambda".equals(arn.service())
                || AwsArnUtils.isForeignPartition(arn, regionResolver.partitionForRegion(functionRegion))
                || AwsArnUtils.isForeignAccount(arn, accountId)) {
            return null;
        }
        String[] resourceParts = arn.resource().split(":");
        if (resourceParts.length != 3) {
            return null;
        }
        long version;
        try {
            version = Long.parseLong(resourceParts[2]);
        } catch (NumberFormatException e) {
            return null;
        }
        return layerStore.getForAccount(accountId, arn.region(), resourceParts[1], version)
                .filter(layer -> layerVersionArn.equals(layer.getLayerVersionArn()))
                .orElse(null);
    }

    /**
     * True when the ARN is a well-formed layer version ARN naming an account or partition other
     * than the caller's, so Floci cannot decide whether it exists. On the live service such a
     * layer resolves through its resource policy, measured against ap-southeast-1: an ARN in
     * another account whose name and version match a layer of the caller's own is
     * {@code AccessDeniedException}, never a substitution. Floci does not yet resolve another
     * account's layer its owner granted with AddLayerVersionPermission, so it treats every foreign
     * ARN as unknowable rather than resolving it inside the caller's own partition.
     */
    public boolean isForeignLayerArn(String layerVersionArn) {
        AwsArnUtils.Arn arn = parseLayerVersionArn(layerVersionArn);
        if (arn == null) {
            return false;
        }
        return isForeignLayerArn(arn);
    }

    /**
     * True when the ARN is a well-formed layer version ARN outside the request's partition.
     * Partitions are isolated, so such a layer is unreachable rather than merely unreadable, and
     * {@link #getLayerVersionByArn} already rejects it outright. Attaching one to a function has
     * to reject too, or Floci would persist an ARN its own lookup path calls invalid.
     */
    public boolean isForeignPartitionLayerArn(String layerVersionArn) {
        return AwsArnUtils.isForeignPartition(parseLayerVersionArn(layerVersionArn), regionResolver.getPartition());
    }

    /**
     * Whether a layer version ARN names a layer of another account than {@code accountId}, which Lambda reads in that
     * account alone, through its owner's resource-based policy, and never as the caller's layer of that name ("an ARN
     * in another account whose name and version match a layer of the caller's own is AccessDeniedException, never a
     * substitution"), so IAM checks it on that ARN alone.
     */
    public boolean actsInItsAccount(String layerVersionArn, String accountId) {
        if (layerVersionArn == null || !LAYER_VERSION_ARN.matcher(layerVersionArn).matches()) {
            return false;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(layerVersionArn);
        return !arn.accountId().isEmpty() && !arn.accountId().equals(accountId);
    }

    private AwsArnUtils.Arn parseLayerVersionArn(String layerVersionArn) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(layerVersionArn);
        } catch (IllegalArgumentException e) {
            return null;
        }
        String[] resourceParts = arn.resource().split(":");
        if (resourceParts.length < 3 || !"layer".equals(resourceParts[0])) {
            return null;
        }
        return arn;
    }

    private boolean isForeignLayerArn(AwsArnUtils.Arn arn) {
        return AwsArnUtils.isForeignPartition(arn, regionResolver.getPartition())
                || AwsArnUtils.isForeignAccount(arn, regionResolver.getAccountId());
    }

    private DeploymentPackage resolveLayerContent(Map<String, Object> content, Path stagingDir) {
        String zipFileBase64 = (String) content.get("ZipFile");
        if (zipFileBase64 != null) {
            return DeploymentPackage.of(Base64.getDecoder().decode(zipFileBase64));
        }

        String s3Bucket = (String) content.get("S3Bucket");
        String s3Key = (String) content.get("S3Key");
        if (s3Bucket != null && s3Key != null) {
            if (s3Service == null) {
                throw new AwsException("ServiceUnavailableException", "S3 service not available", 503);
            }
            String s3ObjectVersion = (String) content.get("S3ObjectVersion");
            try {
                return DeploymentPackage.read(s3Service.openObject(s3Bucket, s3Key, s3ObjectVersion), stagingDir);
            } catch (Exception e) {
                throw new AwsException("InvalidParameterValueException",
                        "Unable to fetch layer content from s3://" + s3Bucket + "/" + s3Key + ": " + e.getMessage(), 400);
            }
        }

        throw new AwsException("InvalidParameterValueException",
                "Layer content must include either ZipFile or S3Bucket/S3Key", 400);
    }

    private Path layersRoot() {
        return MemoryRunDirectory.of(Path.of(config.services().lambda().codePath()), inMemory).resolve("layers");
    }

    private Path getLayerCodePath(String accountId, String region, String layerName, long version) {
        return layersRoot()
                .resolve(pathSegment(accountId))
                .resolve(pathSegment(region))
                .resolve(pathSegment(layerName))
                .resolve(String.valueOf(version));
    }

    // Request region and configured account become path segments, so "." or ".." cannot navigate.
    private static String pathSegment(String value) {
        String sanitized = value.replaceAll("[^a-zA-Z0-9_\\-.]", "_");
        return sanitized.isEmpty() || sanitized.chars().allMatch(c -> c == '.') ? "_" : sanitized;
    }

    private void deleteDirectory(Path dir) {
        try {
            FileTrees.delete(dir);
        } catch (IOException e) {
            LOG.warnv("Failed to delete layer directory {0}: {1}", dir, e.getMessage());
        }
    }
}
