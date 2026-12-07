package io.floci.aws.services.iot;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iot.model.IotPackage;
import io.floci.aws.services.iot.model.IotPackageConfiguration;
import io.floci.aws.services.iot.model.IotPackageVersion;
import io.floci.aws.services.iot.model.IotPackageVersion.S3Location;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeType;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import static io.floci.aws.services.iot.IotRequestBody.requireObject;
import static io.floci.aws.services.iot.IotRequestBody.serializationError;
import static io.floci.aws.services.iot.IotRequestBody.text;

/**
 * The AWS IoT software package catalog: packages, their versions and the catalog's configuration.
 * Metadata only: artifacts are not read, and jobs do not update the {@code $package} shadow.
 */
@ApplicationScoped
public class IotPackageService {

    static final String DRAFT = "DRAFT";
    static final String PUBLISHED = "PUBLISHED";
    static final String DEPRECATED = "DEPRECATED";

    private static final List<String> STATUSES = List.of(DRAFT, PUBLISHED, DEPRECATED);
    private static final List<String> ACTIONS = List.of("PUBLISH", "DEPRECATE");
    private static final String NAME_REGEX = "[a-zA-Z0-9-_.]+";
    private static final Pattern NAME_PATTERN = Pattern.compile(NAME_REGEX);
    private static final String TEXT_REGEX = "[^\\p{C}]*";
    private static final Pattern TEXT_PATTERN = Pattern.compile(TEXT_REGEX);
    private static final int MAX_ATTRIBUTES_BYTES = 3 * 1024;
    private static final int MAX_PAGE = 100;

    private final StorageBackend<String, IotPackage> packageStore;
    private final StorageBackend<String, IotPackageVersion> versionStore;
    private final StorageBackend<String, IotPackageConfiguration> configurationStore;
    private final RegionResolver regionResolver;
    /** Guards every check-then-write, so a package cannot be deleted while a version is added to it. */
    private final Object lock = new Object();

    @Inject
    public IotPackageService(StorageFactory storageFactory, RegionResolver regionResolver) {
        this(storageFactory.create("iot", "iot-packages.json", new TypeReference<Map<String, IotPackage>>() {}),
                storageFactory.create("iot", "iot-package-versions.json",
                        new TypeReference<Map<String, IotPackageVersion>>() {}),
                storageFactory.create("iot", "iot-package-configuration.json",
                        new TypeReference<Map<String, IotPackageConfiguration>>() {}),
                regionResolver);
    }

    IotPackageService(StorageBackend<String, IotPackage> packageStore,
                      StorageBackend<String, IotPackageVersion> versionStore,
                      StorageBackend<String, IotPackageConfiguration> configurationStore,
                      RegionResolver regionResolver) {
        this.packageStore = packageStore;
        this.versionStore = versionStore;
        this.configurationStore = configurationStore;
        this.regionResolver = regionResolver;
    }

    public IotPackage createPackage(String packageName, JsonNode request, String region) {
        requireObject(request);
        name(packageName, "packageName", 128);
        String description = description(request);
        Map<String, String> tags = stringMap(request.path("tags"), "tags");
        synchronized (lock) {
            if (packageStore.get(packageKey(region, packageName)).isPresent()) {
                throw conflict("Package " + packageName + " already exists");
            }
            Instant now = Instant.now();
            IotPackage created = new IotPackage(packageName,
                    regionResolver.buildArn("iot", region, "package/" + packageName), description, null, now, now,
                    tags == null ? Map.of() : tags);
            packageStore.put(packageKey(region, packageName), created);
            return created;
        }
    }

    public IotPackage getPackage(String packageName, String region) {
        name(packageName, "packageName", 128);
        return packageStore.get(packageKey(region, packageName))
                .orElseThrow(() -> notFound("Package " + packageName + " not found"));
    }

    public PaginatedResult<IotPackage> listPackages(Integer maxResults, String nextToken, String region) {
        String prefix = packageKey(region, "");
        List<IotPackage> packages = packageStore.scan(key -> key.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(IotPackage::packageName))
                .toList();
        return Pagination.paginate(packages, IotPackage::packageName, maxResults, nextToken, MAX_PAGE,
                "ValidationException");
    }

    public void updatePackage(String packageName, JsonNode request, String region) {
        requireObject(request);
        String description = description(request);
        String defaultVersionName = text(request.path("defaultVersionName"), "defaultVersionName");
        boolean unsetDefaultVersion = bool(request.path("unsetDefaultVersion"), "unsetDefaultVersion", false);
        if (defaultVersionName != null && unsetDefaultVersion) {
            throw invalid("defaultVersionName and unsetDefaultVersion cannot both be set");
        }
        synchronized (lock) {
            IotPackage current = getPackage(packageName, region);
            String newDefault = current.defaultVersionName();
            if (defaultVersionName != null) {
                if (DRAFT.equals(getPackageVersion(packageName, defaultVersionName, region).status())) {
                    throw invalid("A DRAFT package version cannot be the default version");
                }
                newDefault = defaultVersionName;
            } else if (unsetDefaultVersion) {
                newDefault = null;
            }
            packageStore.put(packageKey(region, packageName), new IotPackage(packageName, current.packageArn(),
                    description != null ? description : current.description(), newDefault, current.creationDate(),
                    Instant.now(), current.tags()));
        }
    }

    /** Deleting a package that does not exist succeeds: the operation models no not-found error. */
    public void deletePackage(String packageName, String region) {
        name(packageName, "packageName", 128);
        synchronized (lock) {
            if (!versions(packageName, region).isEmpty()) {
                throw invalid("Unable to delete package '" + packageName
                        + "' as there are package versions associated with it");
            }
            packageStore.delete(packageKey(region, packageName));
        }
    }

    public IotPackageVersion createPackageVersion(String packageName, String versionName, JsonNode request,
                                                  String region) {
        requireObject(request);
        name(packageName, "packageName", 128);
        name(versionName, "versionName", 64);
        String description = description(request);
        Map<String, String> attributes = attributes(request);
        S3Location artifact = artifact(request.path("artifact"));
        String recipe = recipe(request);
        Map<String, String> tags = stringMap(request.path("tags"), "tags");
        synchronized (lock) {
            requireExistingPackage(packageName, region);
            if (versionStore.get(versionKey(region, packageName, versionName)).isPresent()) {
                throw conflict("Conditional check failure: Received duplicate request for package " + packageName
                        + " version " + versionName);
            }
            Instant now = Instant.now();
            IotPackageVersion created = new IotPackageVersion(packageName, versionName,
                    regionResolver.buildArn("iot", region, "package/" + packageName + "/version/" + versionName),
                    description, attributes == null ? Map.of() : attributes, artifact, recipe, DRAFT, now, now,
                    tags == null ? Map.of() : tags);
            versionStore.put(versionKey(region, packageName, versionName), created);
            return created;
        }
    }

    public IotPackageVersion getPackageVersion(String packageName, String versionName, String region) {
        name(packageName, "packageName", 128);
        name(versionName, "versionName", 64);
        return versionStore.get(versionKey(region, packageName, versionName))
                .orElseThrow(() -> notFound("PackageVersion " + versionName + " for package " + packageName
                        + " not found"));
    }

    /** Newest first by creation date. */
    public PaginatedResult<IotPackageVersion> listPackageVersions(String packageName, String status,
                                                                  Integer maxResults, String nextToken,
                                                                  String region) {
        name(packageName, "packageName", 128);
        if (status != null) {
            oneOf(status, "status", STATUSES);
        }
        requireExistingPackage(packageName, region);
        List<IotPackageVersion> matching = versions(packageName, region).stream()
                .filter(version -> status == null || status.equals(version.status()))
                .toList();
        return Pagination.paginate(matching, IotPackageService::newestFirstKey, maxResults, nextToken, MAX_PAGE,
                "ValidationException");
    }

    /**
     * PUBLISH moves a draft or deprecated version to published, DEPRECATE a published one to deprecated.
     * Attributes, artifact and recipe change only while the version is a draft.
     */
    public void updatePackageVersion(String packageName, String versionName, JsonNode request, String region) {
        requireObject(request);
        String description = description(request);
        Map<String, String> attributes = attributes(request);
        S3Location artifact = artifact(request.path("artifact"));
        String recipe = recipe(request);
        String action = text(request.path("action"), "action");
        if (action != null) {
            oneOf(action, "action", ACTIONS);
        }
        synchronized (lock) {
            IotPackageVersion current = getPackageVersion(packageName, versionName, region);
            if (!DRAFT.equals(current.status()) && (attributes != null || artifact != null || recipe != null)) {
                throw invalid("attributes, artifact and recipe can be updated only while the version is DRAFT");
            }
            versionStore.put(versionKey(region, packageName, versionName), new IotPackageVersion(packageName,
                    versionName, current.packageVersionArn(),
                    description != null ? description : current.description(),
                    attributes != null ? attributes : current.attributes(),
                    artifact != null ? artifact : current.artifact(),
                    recipe != null ? recipe : current.recipe(),
                    action != null ? transition(current.status(), action) : current.status(),
                    current.creationDate(), Instant.now(), current.tags()));
        }
    }

    /** Deleting a missing version of an existing package succeeds; a missing package is refused. */
    public void deletePackageVersion(String packageName, String versionName, String region) {
        name(packageName, "packageName", 128);
        name(versionName, "versionName", 64);
        synchronized (lock) {
            requireExistingPackage(packageName, region);
            boolean isDefault = packageStore.get(packageKey(region, packageName))
                    .filter(stored -> versionName.equals(stored.defaultVersionName()))
                    .isPresent();
            if (isDefault) {
                throw invalid("Version " + versionName + " is the default version of package " + packageName
                        + ": remove the designation with UpdatePackage first");
            }
            versionStore.delete(versionKey(region, packageName, versionName));
        }
    }

    public IotPackageConfiguration getPackageConfiguration(String region) {
        return configurationStore.get(region).orElse(new IotPackageConfiguration(false, null));
    }

    public void updatePackageConfiguration(JsonNode request, String region) {
        requireObject(request);
        JsonNode config = request.path("versionUpdateByJobsConfig");
        if (config.isMissingNode() || config.isNull()) {
            return;
        }
        if (!config.isObject()) {
            throw serializationError("versionUpdateByJobsConfig", JsonNodeType.OBJECT);
        }
        String roleArn = text(config.path("roleArn"), "versionUpdateByJobsConfig.roleArn");
        if (roleArn != null) {
            length(roleArn, "versionUpdateByJobsConfig.roleArn", 20, 2048);
        }
        synchronized (lock) {
            IotPackageConfiguration current = getPackageConfiguration(region);
            configurationStore.put(region, new IotPackageConfiguration(
                    bool(config.path("enabled"), "versionUpdateByJobsConfig.enabled", current.enabled()),
                    roleArn != null ? roleArn : current.roleArn()));
        }
    }

    /** Whether an ARN names a package or one of its versions. */
    static boolean isPackageArn(String arn) {
        return AwsArnUtils.isArn(arn) && AwsArnUtils.parse(arn).resource().startsWith("package/");
    }

    public Map<String, String> listTagsForResource(String arn) {
        String[] segments = AwsArnUtils.parse(arn).resource().split("/");
        String region = AwsArnUtils.parse(arn).region();
        if (segments.length == 2) {
            return packageStore.get(packageKey(region, segments[1]))
                    .filter(stored -> arn.equals(stored.packageArn()))
                    .orElseThrow(() -> notFound("Resource " + arn + " not found"))
                    .tags();
        }
        if (segments.length == 4 && "version".equals(segments[2])) {
            return versionStore.get(versionKey(region, segments[1], segments[3]))
                    .filter(stored -> arn.equals(stored.packageVersionArn()))
                    .orElseThrow(() -> notFound("Resource " + arn + " not found"))
                    .tags();
        }
        throw notFound("Resource " + arn + " not found");
    }

    /**
     * The tags IoT keeps on the package or package version an ARN names, matched on the whole ARN and read in place in
     * the ARN's account and Region, which IAM's {@code aws:ResourceTag} keys take; empty for any other ARN or one IoT
     * does not hold.
     */
    Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "iot")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String[] segments = parsed.resource().split("/");
        if (segments.length == 2 && "package".equals(segments[0])) {
            return AccountAwareStorageBackend.readInAccount(packageStore, parsed.accountId(),
                            packageKey(parsed.region(), segments[1]))
                    .filter(stored -> arn.equals(stored.packageArn()))
                    .<Map<String, String>>map(stored -> new LinkedHashMap<>(stored.tags()))
                    .orElse(Map.of());
        }
        if (segments.length == 4 && "package".equals(segments[0]) && "version".equals(segments[2])) {
            return AccountAwareStorageBackend.readInAccount(versionStore, parsed.accountId(),
                            versionKey(parsed.region(), segments[1], segments[3]))
                    .filter(stored -> arn.equals(stored.packageVersionArn()))
                    .<Map<String, String>>map(stored -> new LinkedHashMap<>(stored.tags()))
                    .orElse(Map.of());
        }
        return Map.of();
    }

    public void tagResource(String arn, Map<String, String> tags) {
        updateTags(arn, current -> {
            Map<String, String> merged = new TreeMap<>(current);
            merged.putAll(tags);
            return merged;
        });
    }

    public void untagResource(String arn, List<String> tagKeys) {
        updateTags(arn, current -> {
            Map<String, String> remaining = new TreeMap<>(current);
            tagKeys.forEach(remaining::remove);
            return remaining;
        });
    }

    private void updateTags(String arn, UnaryOperator<Map<String, String>> change) {
        synchronized (lock) {
            Map<String, String> tags = change.apply(listTagsForResource(arn));
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            String[] segments = parsed.resource().split("/");
            if (segments.length == 2) {
                String key = packageKey(parsed.region(), segments[1]);
                IotPackage current = packageStore.get(key).orElseThrow();
                packageStore.put(key, new IotPackage(current.packageName(), current.packageArn(),
                        current.description(), current.defaultVersionName(), current.creationDate(),
                        current.lastModifiedDate(), tags));
            } else {
                String key = versionKey(parsed.region(), segments[1], segments[3]);
                IotPackageVersion current = versionStore.get(key).orElseThrow();
                versionStore.put(key, new IotPackageVersion(current.packageName(), current.versionName(),
                        current.packageVersionArn(), current.description(), current.attributes(), current.artifact(),
                        current.recipe(), current.status(), current.creationDate(), current.lastModifiedDate(),
                        tags));
            }
        }
    }

    private void requireExistingPackage(String packageName, String region) {
        if (packageStore.get(packageKey(region, packageName)).isEmpty()) {
            // None of the operations that check this models ResourceNotFoundException.
            throw invalid("Package with packageName: " + packageName + " not found");
        }
    }

    private List<IotPackageVersion> versions(String packageName, String region) {
        String prefix = versionKey(region, packageName, "");
        return versionStore.scan(key -> key.startsWith(prefix));
    }

    /** A key whose ascending order is newest first, then version name, for listing and its page tokens. */
    private static String newestFirstKey(IotPackageVersion version) {
        Instant created = version.creationDate();
        return String.format(Locale.ROOT, "%019d.%09d/%s", Long.MAX_VALUE - created.getEpochSecond(),
                999_999_999 - created.getNano(), version.versionName());
    }

    private static String transition(String status, String action) {
        if ("PUBLISH".equals(action) && !PUBLISHED.equals(status)) {
            return PUBLISHED;
        }
        if ("DEPRECATE".equals(action) && PUBLISHED.equals(status)) {
            return DEPRECATED;
        }
        throw invalid("Action " + action + " is not allowed on a " + status + " package version");
    }

    private static String description(JsonNode request) {
        String description = text(request.path("description"), "description");
        if (description != null) {
            length(description, "description", 0, 1024);
            if (!TEXT_PATTERN.matcher(description).matches()) {
                throw violation(SmithyValidationErrors.pattern("description", description, TEXT_REGEX));
            }
        }
        return description;
    }

    private static String recipe(JsonNode request) {
        String recipe = text(request.path("recipe"), "recipe");
        if (recipe != null) {
            length(recipe, "recipe", 0, 3072);
        }
        return recipe;
    }

    private static Map<String, String> attributes(JsonNode request) {
        Map<String, String> attributes = stringMap(request.path("attributes"), "attributes");
        if (attributes == null) {
            return null;
        }
        int bytes = 0;
        for (Map.Entry<String, String> entry : attributes.entrySet()) {
            if (entry.getValue().isEmpty() || !TEXT_PATTERN.matcher(entry.getValue()).matches()) {
                throw invalid("attributes values must be non-empty text without control characters");
            }
            bytes += entry.getKey().getBytes(StandardCharsets.UTF_8).length
                    + entry.getValue().getBytes(StandardCharsets.UTF_8).length;
        }
        if (bytes > MAX_ATTRIBUTES_BYTES) {
            throw invalid("The combined size of attributes cannot exceed 3 KB");
        }
        return attributes;
    }

    private static S3Location artifact(JsonNode artifact) {
        if (artifact.isMissingNode() || artifact.isNull()) {
            return null;
        }
        if (!artifact.isObject()) {
            throw serializationError("artifact", JsonNodeType.OBJECT);
        }
        JsonNode location = artifact.path("s3Location");
        if (location.isMissingNode() || location.isNull()) {
            return new S3Location(null, null, null);
        }
        if (!location.isObject()) {
            throw serializationError("artifact.s3Location", JsonNodeType.OBJECT);
        }
        String bucket = text(location.path("bucket"), "artifact.s3Location.bucket");
        String key = text(location.path("key"), "artifact.s3Location.key");
        if (bucket != null && bucket.isEmpty() || key != null && key.isEmpty()) {
            throw invalid("artifact.s3Location bucket and key cannot be empty");
        }
        return new S3Location(bucket, key, text(location.path("version"), "artifact.s3Location.version"));
    }

    /** A string-to-string member, null when it is absent or null. */
    private static Map<String, String> stringMap(JsonNode node, String member) {
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw serializationError(member, JsonNodeType.OBJECT);
        }
        Map<String, String> values = new LinkedHashMap<>();
        node.properties().forEach(entry -> {
            String value = text(entry.getValue(), member + "." + entry.getKey());
            if (value == null) {
                throw invalid(member + "." + entry.getKey() + " cannot be null");
            }
            values.put(entry.getKey(), value);
        });
        return Collections.unmodifiableMap(values);
    }

    private static boolean bool(JsonNode node, String member, boolean fallback) {
        if (node.isMissingNode() || node.isNull()) {
            return fallback;
        }
        if (!node.isBoolean()) {
            throw serializationError(member, JsonNodeType.BOOLEAN);
        }
        return node.booleanValue(fallback);
    }

    private static void name(String value, String member, int max) {
        length(value, member, 1, max);
        if (!NAME_PATTERN.matcher(value).matches()) {
            throw violation(SmithyValidationErrors.pattern(member, value, NAME_REGEX));
        }
    }

    private static void length(String value, String member, int min, int max) {
        if (value.length() < min || value.length() > max) {
            throw violation(SmithyValidationErrors.lengthOutOfRange(member, value, min, max));
        }
    }

    private static void oneOf(String value, String member, List<String> allowed) {
        if (!allowed.contains(value)) {
            throw violation(SmithyValidationErrors.notInEnum(value, member, allowed));
        }
    }

    private static AwsException violation(String violation) {
        return SmithyValidationErrors.exception("ValidationException", violation);
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    private static AwsException notFound(String message) {
        return new AwsException("ResourceNotFoundException", message, 404);
    }

    private static AwsException conflict(String message) {
        return new AwsException("ConflictException", message, 409);
    }

    private static String packageKey(String region, String packageName) {
        return "package:" + region + ":" + packageName;
    }

    private static String versionKey(String region, String packageName, String versionName) {
        return "package-version:" + region + ":" + packageName + "/" + versionName;
    }
}
