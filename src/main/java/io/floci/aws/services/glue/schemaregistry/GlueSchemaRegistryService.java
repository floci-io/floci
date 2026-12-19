package io.floci.aws.services.glue.schemaregistry;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.glue.schemaregistry.model.MetadataInfo;
import io.floci.aws.services.glue.schemaregistry.model.Registry;
import io.floci.aws.services.glue.schemaregistry.model.RegistryId;
import io.floci.aws.services.glue.schemaregistry.model.Schema;
import io.floci.aws.services.glue.schemaregistry.model.SchemaId;
import io.floci.aws.services.glue.schemaregistry.model.SchemaVersion;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageJson;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static io.floci.aws.core.storage.AccountAwareStorageBackend.getInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.putInAccount;

@ApplicationScoped
public class GlueSchemaRegistryService {

    private static final Logger LOG = Logger.getLogger(GlueSchemaRegistryService.class);

    static final String DEFAULT_REGISTRY_NAME = "default-registry";
    private static final Pattern NAME_PATTERN = Pattern.compile("^[A-Za-z0-9_$#.\\-]+$");
    // Separates a key's Region from the registry name: names hold no ':', so a key stored before is told apart.
    private static final String KEY_SEPARATOR = "::";
    private static final int NAME_MAX_LENGTH = 255;
    private static final int DEFAULT_MAX_RESULTS = 100;
    private static final int MAX_MAX_RESULTS = 100;
    private static final int METADATA_QUERY_DEFAULT_PAGE_SIZE = 25;
    private static final int METADATA_QUERY_MAX_PAGE_SIZE = 50;
    private static final int MAX_DELETE_SCHEMA_VERSIONS = 25;
    private static final int MAX_LOOKUP_FORMAT_ATTEMPTS = 4;
    private static final int MAX_SCHEMA_DEFINITION_LENGTH = 170_000;

    private static final Set<String> DATA_FORMATS = Set.of("AVRO", "JSON", "PROTOBUF");
    private static final Set<String> COMPATIBILITY_MODES = Set.of(
            "NONE", "DISABLED", "BACKWARD", "BACKWARD_ALL",
            "FORWARD", "FORWARD_ALL", "FULL", "FULL_ALL");

    private final StorageBackend<String, Registry> registryStore;
    private final StorageBackend<String, Schema> schemaStore;
    private final StorageBackend<String, SchemaVersion> versionStore;
    private final StorageBackend<String, Map<String, MetadataInfo>> metadataStore;
    private final RegionResolver regionResolver;

    private final Map<String, NavigableMap<Long, String>> versionByNumber = new ConcurrentHashMap<>();
    private final Map<String, Map<String, String>> versionByDefinitionHash = new ConcurrentHashMap<>();

    @Inject
    public GlueSchemaRegistryService(StorageFactory storageFactory, RegionResolver regionResolver) {
        this(
                storageFactory.create("glue", "registries.json", new TypeReference<Map<String, Registry>>() {}),
                storageFactory.create("glue", "schemas.json", new TypeReference<Map<String, Schema>>() {}),
                storageFactory.create("glue", "schema_versions.json", new TypeReference<Map<String, SchemaVersion>>() {}),
                storageFactory.create("glue", "schema_metadata.json", new TypeReference<Map<String, Map<String, MetadataInfo>>>() {}),
                regionResolver
        );
    }

    GlueSchemaRegistryService(StorageBackend<String, Registry> registryStore,
                              RegionResolver regionResolver) {
        this(registryStore,
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                regionResolver);
    }

    GlueSchemaRegistryService(StorageBackend<String, Registry> registryStore,
                              StorageBackend<String, Schema> schemaStore,
                              StorageBackend<String, SchemaVersion> versionStore,
                              StorageBackend<String, Map<String, MetadataInfo>> metadataStore,
                              RegionResolver regionResolver) {
        this.registryStore = registryStore;
        this.schemaStore = schemaStore;
        this.versionStore = versionStore;
        this.metadataStore = metadataStore;
        this.regionResolver = regionResolver;
    }

    @PostConstruct
    void afterCdiInit() {
        migrateLegacyKeys();
        rebuildVersionIndexes();
    }

    // ---- Registry --------------------------------------------------------

    public Registry createRegistry(String name, String description, Map<String, String> tags, String region) {
        validateName(name, "RegistryName");
        if (registryStore.get(registryKey(region, name)).isPresent()) {
            throw new AwsException("AlreadyExistsException", "Registry already exists: " + name, 400);
        }
        Registry registry = new Registry(name);
        registry.setDescription(description);
        registry.setTags(tags);
        registry.setRegistryArn(buildRegistryArn(region, name));
        registryStore.put(registryKey(region, name), registry);
        LOG.infov("Created Glue Registry: {0}", name);
        return registry;
    }

    /**
     * The registry of {@code region} that {@code registryId} names. Registries are Regional: another Region's,
     * by name or by ARN, is not found, as one that doesn't exist.
     */
    public Registry getRegistry(RegistryId registryId, String region) {
        String name = resolveRegistryName(registryId);
        requireArnInRegion(registryId == null ? null : registryId.getRegistryArn(), region,
                () -> new AwsException("EntityNotFoundException", "Registry not found: " + name, 400));
        if (DEFAULT_REGISTRY_NAME.equals(name) && registryStore.get(registryKey(region, name)).isEmpty()) {
            return autoCreateDefaultRegistry(region);
        }
        return registryStore.get(registryKey(region, name))
                .orElseThrow(() -> new AwsException("EntityNotFoundException", "Registry not found: " + name, 400));
    }

    public List<Registry> listRegistries(String region) {
        return sortedRegistries(region);
    }

    public Page<Registry> listRegistries(String region, Integer maxResults, String nextToken) {
        return paginate(sortedRegistries(region), maxResults, nextToken);
    }

    public Registry updateRegistry(RegistryId registryId, String description, String region) {
        Registry registry = getRegistry(registryId, region);
        registry.setDescription(description);
        registry.setUpdatedTime(Instant.now());
        registryStore.put(registryKey(region, registry.getRegistryName()), registry);
        return registry;
    }

    public synchronized Registry deleteRegistry(RegistryId registryId, String region) {
        Registry registry = getRegistry(registryId, region);
        String prefix = registryKey(region, registry.getRegistryName()) + ":";
        for (Schema schema : schemaStore.scan(k -> k.startsWith(prefix))) {
            deleteSchemaByKey(schemaKey(schema), schema);
        }
        registry.setStatus("DELETING");
        registryStore.delete(registryKey(region, registry.getRegistryName()));
        LOG.infov("Deleted Glue Registry: {0}", registry.getRegistryName());
        return registry;
    }

    // ---- Schema ----------------------------------------------------------

    public synchronized SchemaWithFirstVersion createSchema(RegistryId registryId,
                                                            String schemaName,
                                                            String dataFormat,
                                                            String compatibility,
                                                            String description,
                                                            String definition,
                                                            Map<String, String> tags,
                                                            String region) {
        validateName(schemaName, "SchemaName");
        validateDataFormat(dataFormat);
        String compat = compatibility != null ? compatibility : "BACKWARD";
        validateCompatibility(compat);
        validateDefinitionRequired(definition);
        Registry registry = getRegistry(registryId, region);
        String schemaKey = schemaKey(region, registry.getRegistryName(), schemaName);
        if (schemaStore.get(schemaKey).isPresent()) {
            throw new AwsException("AlreadyExistsException",
                    "Schema already exists: " + registry.getRegistryName() + "/" + schemaName, 400);
        }
        String defError = SchemaCompatibilityChecker.validateDefinition(definition, dataFormat);
        if (defError != null) {
            throw new AwsException("InvalidInputException",
                    "Schema definition is not valid " + dataFormat + ": " + defError, 400);
        }

        Instant now = Instant.now();
        Schema schema = new Schema();
        schema.setRegistryName(registry.getRegistryName());
        schema.setRegistryArn(registry.getRegistryArn());
        schema.setSchemaName(schemaName);
        schema.setSchemaArn(buildSchemaArn(region, registry.getRegistryName(), schemaName));
        schema.setDescription(description);
        schema.setDataFormat(dataFormat);
        schema.setCompatibility(compat);
        schema.setSchemaStatus("AVAILABLE");
        schema.setSchemaCheckpoint(1L);
        schema.setLatestSchemaVersion(1L);
        schema.setNextSchemaVersion(2L);
        schema.setCreatedTime(now);
        schema.setUpdatedTime(now);
        schema.setTags(tags);

        SchemaVersion version = new SchemaVersion();
        version.setSchemaVersionId(UUID.randomUUID().toString());
        version.setSchemaArn(schema.getSchemaArn());
        version.setVersionNumber(1L);
        version.setStatus("AVAILABLE");
        version.setSchemaDefinition(definition);
        version.setDataFormat(dataFormat);
        version.setCreatedTime(now);

        schemaStore.put(schemaKey, schema);
        versionStore.put(version.getSchemaVersionId(), version);
        indexVersion(schemaKey, version);
        LOG.infov("Created Glue Schema {0}/{1} (version 1: {2})",
                registry.getRegistryName(), schemaName, version.getSchemaVersionId());
        return new SchemaWithFirstVersion(schema, version);
    }

    public Schema getSchema(SchemaId schemaId, String region) {
        return resolveSchema(schemaId, region);
    }

    public List<Schema> listSchemas(RegistryId registryId, String region) {
        Registry registry = getRegistry(registryId, region);
        String prefix = registryKey(region, registry.getRegistryName()) + ":";
        return sortedSchemas(prefix);
    }

    public Page<Schema> listSchemas(RegistryId registryId, String region, Integer maxResults, String nextToken) {
        Registry registry = getRegistry(registryId, region);
        String prefix = registryKey(region, registry.getRegistryName()) + ":";
        return paginate(sortedSchemas(prefix), maxResults, nextToken);
    }

    public synchronized Schema updateSchema(SchemaId schemaId,
                                            String compatibility,
                                            String description,
                                            String region) {
        return updateSchema(schemaId, compatibility, description, null, region);
    }

    public synchronized Schema updateSchema(SchemaId schemaId,
                                            String compatibility,
                                            String description,
                                            Long checkpointVersionNumber,
                                            String region) {
        Schema schema = resolveSchema(schemaId, region);
        if (compatibility != null && !compatibility.isBlank()) {
            validateCompatibility(compatibility);
            schema.setCompatibility(compatibility);
        }
        if (description != null) {
            schema.setDescription(description);
        }
        if (checkpointVersionNumber != null) {
            validateCheckpointVersionExists(schema, checkpointVersionNumber);
            schema.setSchemaCheckpoint(checkpointVersionNumber);
        }
        schema.setUpdatedTime(Instant.now());
        schemaStore.put(schemaKey(schema), schema);
        return schema;
    }

    public synchronized Schema deleteSchema(SchemaId schemaId, String region) {
        Schema schema = resolveSchema(schemaId, region);
        String key = schemaKey(schema);
        int versionsDeleted = deleteSchemaByKey(key, schema);
        schema.setSchemaStatus("DELETING");
        LOG.infov("Deleted Glue Schema {0}/{1} ({2} versions)",
                schema.getRegistryName(), schema.getSchemaName(), versionsDeleted);
        return schema;
    }

    // ---- Schema versions -------------------------------------------------

    public synchronized SchemaVersion registerSchemaVersion(SchemaId schemaId, String definition, String region) {
        validateDefinitionRequired(definition);
        Schema schema = resolveSchema(schemaId, region);
        String dataFormat = schema.getDataFormat();
        String defError = SchemaCompatibilityChecker.validateDefinition(definition, dataFormat);
        if (defError != null) {
            throw new AwsException("InvalidInputException",
                    "Schema definition is not valid " + dataFormat + ": " + defError, 400);
        }

        String schemaKey = schemaKey(schema);
        String hash = canonicalHash(definition, dataFormat);
        Map<String, String> hashIndex = versionByDefinitionHash.computeIfAbsent(schemaKey, k -> new ConcurrentHashMap<>());
        String existingId = hashIndex.get(hash);
        if (existingId != null) {
            return versionStore.get(existingId)
                    .orElseThrow(() -> new AwsException("EntityNotFoundException",
                            "Indexed schema version vanished: " + existingId, 400));
        }

        if ("DISABLED".equals(schema.getCompatibility())) {
            throw new AwsException("InvalidInputException",
                    "Compatibility DISABLED does not allow versioning. SchemaId: SchemaId(schemaArn="
                            + schemaId.getSchemaArn() + ", schemaName=" + schemaId.getSchemaName()
                            + ", registryName=" + schemaId.getRegistryName() + ")", 400);
        }

        List<String> existingDefs = orderedDefinitions(schemaKey);
        SchemaCompatibilityChecker.Result compat =
                SchemaCompatibilityChecker.check(schema.getCompatibility(), existingDefs, definition, dataFormat);
        if (!compat.compatible()) {
            throw new AwsException("InvalidInputException",
                    "Schema is incompatible: " + compat.reason(), 400);
        }

        Instant now = Instant.now();
        long nextVersion = schema.getNextSchemaVersion() != null ? schema.getNextSchemaVersion() : 1L;
        SchemaVersion version = new SchemaVersion();
        version.setSchemaVersionId(UUID.randomUUID().toString());
        version.setSchemaArn(schema.getSchemaArn());
        version.setVersionNumber(nextVersion);
        version.setStatus("AVAILABLE");
        version.setSchemaDefinition(definition);
        version.setDataFormat(dataFormat);
        version.setCreatedTime(now);

        schema.setLatestSchemaVersion(nextVersion);
        schema.setNextSchemaVersion(nextVersion + 1);
        schema.setUpdatedTime(now);

        schemaStore.put(schemaKey, schema);
        versionStore.put(version.getSchemaVersionId(), version);
        indexVersion(schemaKey, version);
        LOG.infov("Registered Glue Schema version {0}/{1} v{2} ({3})",
                schema.getRegistryName(), schema.getSchemaName(), nextVersion, version.getSchemaVersionId());
        return version;
    }

    public SchemaVersion getSchemaVersion(SchemaId schemaId,
                                          String schemaVersionId,
                                          Long versionNumber,
                                          boolean latestVersion,
                                          String region) {
        if (schemaVersionId != null && !schemaVersionId.isBlank()) {
            return versionIn(schemaVersionId, region);
        }
        Schema schema = resolveSchema(schemaId, region);
        String schemaKey = schemaKey(schema);
        NavigableMap<Long, String> byNumber = versionByNumber.get(schemaKey);
        if (byNumber == null || byNumber.isEmpty()) {
            throw new AwsException("EntityNotFoundException", "No schema versions for " + schemaKey, 400);
        }
        Long target;
        if (latestVersion) {
            target = byNumber.lastKey();
        } else if (versionNumber != null) {
            target = versionNumber;
        } else {
            throw new AwsException("InvalidInputException",
                    "Either SchemaVersionId, VersionNumber, or LatestVersion=true is required", 400);
        }
        String id = byNumber.get(target);
        if (id == null) {
            throw new AwsException("EntityNotFoundException",
                    "Schema version " + target + " not found for " + schemaKey, 400);
        }
        return versionStore.get(id)
                .orElseThrow(() -> new AwsException("EntityNotFoundException",
                        "Schema version vanished: " + id, 400));
    }

    public List<SchemaVersion> listSchemaVersions(SchemaId schemaId, String region) {
        Schema schema = resolveSchema(schemaId, region);
        return sortedSchemaVersions(schema);
    }

    public Page<SchemaVersion> listSchemaVersions(SchemaId schemaId, String region,
                                                  Integer maxResults, String nextToken) {
        Schema schema = resolveSchema(schemaId, region);
        return paginate(sortedSchemaVersions(schema), maxResults, nextToken);
    }

    private List<SchemaVersion> sortedSchemaVersions(Schema schema) {
        String key = schemaKey(schema);
        NavigableMap<Long, String> byNumber = versionByNumber.get(key);
        if (byNumber == null || byNumber.isEmpty()) {
            return List.of();
        }
        List<SchemaVersion> out = new ArrayList<>(byNumber.size());
        for (String id : byNumber.values()) {
            versionStore.get(id).ifPresent(out::add);
        }
        return out;
    }

    public synchronized List<VersionDeletionResult> deleteSchemaVersions(SchemaId schemaId,
                                                                         String versionsExpression,
                                                                         String region) {
        if (versionsExpression == null || versionsExpression.isBlank()) {
            throw new AwsException("InvalidInputException", "Versions expression is required", 400);
        }
        Schema schema = resolveSchema(schemaId, region);
        String key = schemaKey(schema);
        NavigableMap<Long, String> byNumber = versionByNumber.get(key);
        if (byNumber == null) {
            byNumber = new ConcurrentSkipListMap<>();
        }
        List<Long> versions = parseVersionsExpression(versionsExpression);
        List<VersionDeletionResult> results = new ArrayList<>(versions.size());
        Long latestRemaining = byNumber.isEmpty() ? null : byNumber.lastKey();

        for (Long v : versions) {
            // Glue forbids deleting the latest version while older versions exist.
            if (latestRemaining != null && v.equals(latestRemaining) && byNumber.size() > 1) {
                results.add(new VersionDeletionResult(v, "InvalidInputException",
                        "Cannot delete the latest version while older versions remain"));
                continue;
            }
            if (schema.getSchemaCheckpoint() != null && v.equals(schema.getSchemaCheckpoint())) {
                results.add(new VersionDeletionResult(v, "InvalidInputException",
                        "Cannot delete the checkpoint version"));
                continue;
            }
            String id = byNumber.get(v);
            if (id == null) {
                results.add(new VersionDeletionResult(v, "EntityNotFoundException",
                        "Version " + v + " not found"));
                continue;
            }
            String hash = versionStore.get(id)
                    .map(sv -> canonicalHash(sv.getSchemaDefinition(), sv.getDataFormat()))
                    .orElse(null);
            versionStore.delete(id);
            metadataStore.delete(id);
            byNumber.remove(v);
            if (hash != null) {
                Map<String, String> hashIndex = versionByDefinitionHash.get(key);
                if (hashIndex != null && hashIndex.remove(hash, id)) {
                    for (String remainingId : byNumber.values()) {
                        SchemaVersion remaining = versionStore.get(remainingId).orElse(null);
                        if (remaining != null && hash.equals(canonicalHash(
                                remaining.getSchemaDefinition(), remaining.getDataFormat()))) {
                            hashIndex.putIfAbsent(hash, remainingId);
                            break;
                        }
                    }
                }
            }
            if (v.equals(latestRemaining)) {
                latestRemaining = byNumber.isEmpty() ? null : byNumber.lastKey();
            }
            results.add(new VersionDeletionResult(v, null, null));
        }

        if (byNumber.isEmpty()) {
            versionByNumber.remove(key);
            versionByDefinitionHash.remove(key);
            schema.setLatestSchemaVersion(null);
        } else {
            schema.setLatestSchemaVersion(byNumber.lastKey());
        }
        schema.setUpdatedTime(Instant.now());
        schemaStore.put(key, schema);
        return results;
    }

    public String getSchemaVersionsDiff(SchemaId schemaId, Long firstVersion, Long secondVersion, String region) {
        if (firstVersion == null || secondVersion == null) {
            throw new AwsException("InvalidInputException",
                    "Both FirstSchemaVersionNumber and SecondSchemaVersionNumber are required", 400);
        }
        SchemaVersion first = getSchemaVersion(schemaId, null, firstVersion, false, region);
        SchemaVersion second = getSchemaVersion(schemaId, null, secondVersion, false, region);
        return simpleUnifiedDiff(
                "v" + first.getVersionNumber(), first.getSchemaDefinition(),
                "v" + second.getVersionNumber(), second.getSchemaDefinition());
    }

    // ---- Metadata --------------------------------------------------------

    public synchronized MetadataPutResult putSchemaVersionMetadata(String schemaVersionId,
                                                                    String key,
                                                                    String value,
                                                                    String region) {
        validateMetadataKeyValue(key, value);
        SchemaVersion version = versionIn(schemaVersionId, region);

        Map<String, MetadataInfo> metadata = metadataStore.get(schemaVersionId).orElseGet(LinkedHashMap::new);
        MetadataInfo info = metadata.get(key);
        Instant now = Instant.now();
        if (info == null) {
            info = new MetadataInfo(value, now);
        } else if (value.equals(info.getMetadataValue())) {
            throw new AwsException("AlreadyExistsException",
                    "Metadata key/value pair already exists: " + key + "=" + value, 400);
        } else {
            // Demote current value into OtherMetadataValueList; check duplicate among history.
            List<MetadataInfo.OtherMetadataValueListItem> history =
                    info.getOtherMetadataValueList() != null
                            ? new ArrayList<>(info.getOtherMetadataValueList())
                            : new ArrayList<>();
            for (MetadataInfo.OtherMetadataValueListItem item : history) {
                if (value.equals(item.getMetadataValue())) {
                    throw new AwsException("AlreadyExistsException",
                            "Metadata key/value pair already exists: " + key + "=" + value, 400);
                }
            }
            history.add(0,
                    new MetadataInfo.OtherMetadataValueListItem(info.getMetadataValue(), info.getCreatedTime()));
            info = new MetadataInfo(value, now);
            info.setOtherMetadataValueList(history);
        }
        metadata.put(key, info);
        metadataStore.put(schemaVersionId, metadata);
        return new MetadataPutResult(schemaForVersion(version), version, key, value);
    }

    public synchronized MetadataPutResult removeSchemaVersionMetadata(String schemaVersionId,
                                                                       String key,
                                                                       String value,
                                                                       String region) {
        validateMetadataKeyValue(key, value);
        SchemaVersion version = versionIn(schemaVersionId, region);

        Map<String, MetadataInfo> metadata = metadataStore.get(schemaVersionId)
                .orElseThrow(() -> new AwsException("EntityNotFoundException",
                        "Metadata not found for schema version: " + schemaVersionId, 400));
        MetadataInfo info = metadata.get(key);
        if (info == null) {
            throw new AwsException("EntityNotFoundException",
                    "Metadata key not found: " + key, 400);
        }

        if (value.equals(info.getMetadataValue())) {
            // Remove current; promote first OtherMetadataValueList entry.
            List<MetadataInfo.OtherMetadataValueListItem> history = info.getOtherMetadataValueList();
            if (history == null || history.isEmpty()) {
                metadata.remove(key);
            } else {
                MetadataInfo.OtherMetadataValueListItem promoted = history.get(0);
                MetadataInfo replacement = new MetadataInfo(promoted.getMetadataValue(), promoted.getCreatedTime());
                if (history.size() > 1) {
                    replacement.setOtherMetadataValueList(new ArrayList<>(history.subList(1, history.size())));
                }
                metadata.put(key, replacement);
            }
        } else {
            // Remove from OtherMetadataValueList.
            List<MetadataInfo.OtherMetadataValueListItem> history = info.getOtherMetadataValueList();
            if (history == null) {
                throw new AwsException("EntityNotFoundException",
                        "Metadata key/value not found: " + key + "=" + value, 400);
            }
            boolean removed = history.removeIf(it -> value.equals(it.getMetadataValue()));
            if (!removed) {
                throw new AwsException("EntityNotFoundException",
                        "Metadata key/value not found: " + key + "=" + value, 400);
            }
            info.setOtherMetadataValueList(history.isEmpty() ? null : history);
            metadata.put(key, info);
        }

        if (metadata.isEmpty()) {
            metadataStore.delete(schemaVersionId);
        } else {
            metadataStore.put(schemaVersionId, metadata);
        }
        return new MetadataPutResult(schemaForVersion(version), version, key, value);
    }

    public Map<String, MetadataInfo> querySchemaVersionMetadata(String schemaVersionId,
                                                                List<MetadataKeyValueFilter> metadataList,
                                                                String region) {
        versionIn(schemaVersionId, region);
        Map<String, MetadataInfo> stored = metadataStore.get(schemaVersionId).orElse(Map.of());
        if (metadataList == null || metadataList.isEmpty()) {
            return stored;
        }
        Map<String, MetadataInfo> filtered = new LinkedHashMap<>();
        for (MetadataKeyValueFilter f : metadataList) {
            MetadataInfo info = stored.get(f.metadataKey());
            if (info == null) continue;
            if (f.metadataValue() == null || f.metadataValue().isBlank()) {
                filtered.put(f.metadataKey(), info);
            } else if (f.metadataValue().equals(info.getMetadataValue())) {
                filtered.put(f.metadataKey(), info);
            } else if (info.getOtherMetadataValueList() != null) {
                for (MetadataInfo.OtherMetadataValueListItem item : info.getOtherMetadataValueList()) {
                    if (f.metadataValue().equals(item.getMetadataValue())) {
                        filtered.put(f.metadataKey(), info);
                        break;
                    }
                }
            }
        }
        return filtered;
    }

    private static String filterScope(String part) {
        return part == null ? "-" : part.length() + ":" + part;
    }

    public PaginatedResult<Map.Entry<String, MetadataInfo>> querySchemaVersionMetadata(
            String schemaVersionId, List<MetadataKeyValueFilter> metadataList, String region,
            Integer maxResults, String nextToken) {
        int limit = Pagination.validatePageSize(maxResults, METADATA_QUERY_DEFAULT_PAGE_SIZE,
                METADATA_QUERY_MAX_PAGE_SIZE, "InvalidInputException");
        Map<String, MetadataInfo> matched = querySchemaVersionMetadata(schemaVersionId, metadataList, region);
        String filters = metadataList == null ? "" : metadataList.stream()
                .map(f -> filterScope(f.metadataKey()) + "/" + filterScope(f.metadataValue()))
                .sorted()
                .collect(Collectors.joining(","));
        String namespace = "QuerySchemaVersionMetadata|" + region + "|" + schemaVersionId + "|" + Digests.sha256Hex(filters);
        return Pagination.paginate(List.copyOf(matched.entrySet()), Map.Entry::getKey, limit, nextToken, namespace,
                token -> new AwsException("InvalidInputException", "Invalid NextToken", 400));
    }

    // ---- Tags ------------------------------------------------------------

    public synchronized void tagResource(String resourceArn, Map<String, String> tagsToAdd, String region) {
        if (tagsToAdd == null || tagsToAdd.isEmpty()) {
            return;
        }
        TaggedResource resource = resolveTaggedResource(resourceArn, region);
        Map<String, String> tags = resource.getTags();
        if (tags == null) {
            tags = new LinkedHashMap<>();
        } else {
            tags = new LinkedHashMap<>(tags);
        }
        tags.putAll(tagsToAdd);
        resource.setTags(tags);
        resource.persist();
    }

    public synchronized void untagResource(String resourceArn, List<String> tagKeysToRemove, String region) {
        if (tagKeysToRemove == null || tagKeysToRemove.isEmpty()) {
            return;
        }
        TaggedResource resource = resolveTaggedResource(resourceArn, region);
        Map<String, String> tags = resource.getTags();
        if (tags == null || tags.isEmpty()) {
            return;
        }
        Map<String, String> updated = new LinkedHashMap<>(tags);
        for (String key : tagKeysToRemove) {
            updated.remove(key);
        }
        resource.setTags(updated.isEmpty() ? null : updated);
        resource.persist();
    }

    /**
     * A copy of the tags of the registry or the schema stored under {@code arn} in the account and Region it names,
     * matched on the whole ARN and read in place; empty for an ARN naming nothing stored, or any other resource.
     */
    public Map<String, String> storedTags(String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String resource = parsed.resource();
        Map<String, String> tags = null;
        if (resource.startsWith("registry/")) {
            tags = AccountAwareStorageBackend.readInAccount(registryStore, parsed.accountId(),
                            registryKey(parsed.region(), resource.substring("registry/".length())))
                    .filter(registry -> arn.equals(registry.getRegistryArn()))
                    .map(Registry::getTags)
                    .orElse(null);
        } else if (resource.startsWith("schema/")) {
            String[] names = resource.substring("schema/".length()).split("/", 2);
            if (names.length == 2) {
                tags = AccountAwareStorageBackend.readInAccount(schemaStore, parsed.accountId(),
                                schemaKey(parsed.region(), names[0], names[1]))
                        .filter(schema -> arn.equals(schema.getSchemaArn()))
                        .map(Schema::getTags)
                        .orElse(null);
            }
        }
        return tags == null ? Map.of() : new LinkedHashMap<>(tags);
    }

    public Map<String, String> getTags(String resourceArn, String region) {
        TaggedResource resource = resolveTaggedResource(resourceArn, region);
        Map<String, String> tags = resource.getTags();
        return tags != null ? tags : Map.of();
    }

    public CheckValidityResult checkSchemaVersionValidity(String dataFormat, String definition) {
        validateDataFormat(dataFormat);
        if (definition == null || definition.isBlank()) {
            return new CheckValidityResult(false, "SchemaDefinition is required");
        }
        String error = SchemaCompatibilityChecker.validateDefinition(definition, dataFormat);
        if (error == null) {
            return new CheckValidityResult(true, null);
        }
        return new CheckValidityResult(false, error);
    }

    public SchemaVersion getSchemaByDefinition(SchemaId schemaId, String definition, String region) {
        validateDefinitionRequired(definition);
        Schema schema = resolveSchema(schemaId, region);
        String schemaKey = schemaKey(schema);
        String dataFormat = schema.getDataFormat();
        for (int attempt = 0; attempt < MAX_LOOKUP_FORMAT_ATTEMPTS; attempt++) {
            String hash = canonicalHash(definition, dataFormat);
            synchronized (this) {
                String currentFormat = schemaStore.get(schemaKey)
                        .orElseThrow(() -> new AwsException("EntityNotFoundException",
                                "Schema is not found. " + schema.getRegistryName() + "/" + schema.getSchemaName(), 400))
                        .getDataFormat();
                if (!dataFormat.equals(currentFormat)) {
                    dataFormat = currentFormat;
                    continue;
                }
                Map<String, String> hashIndex = versionByDefinitionHash.get(schemaKey);
                String id = hashIndex != null ? hashIndex.get(hash) : null;
                if (id == null) {
                    throw new AwsException("EntityNotFoundException",
                            "Schema version is not found. Definition not found in " + schemaKey, 400);
                }
                return versionStore.get(id)
                        .orElseThrow(() -> new AwsException("EntityNotFoundException",
                                "Schema version vanished: " + id, 400));
            }
        }
        throw new AwsException("InternalServiceException",
                "Schema format changed repeatedly during definition lookup: " + schemaKey, 500);
    }

    // ---- Helpers ---------------------------------------------------------

    public record VersionWithSchema(SchemaVersion version, Schema schema) {}

    public record SchemaWithFirstVersion(Schema schema, SchemaVersion firstVersion) {}

    public record VersionDeletionResult(long versionNumber, String errorCode, String errorMessage) {}

    public record CheckValidityResult(boolean valid, String error) {}

    public record MetadataPutResult(Schema schema, SchemaVersion version, String metadataKey, String metadataValue) {}

    public record MetadataKeyValueFilter(String metadataKey, String metadataValue) {}

    public record Page<T>(List<T> items, String nextToken) {}

    private interface TaggedResource {
        Map<String, String> getTags();
        void setTags(Map<String, String> tags);
        void persist();
    }

    /** The registry or schema {@code resourceArn} names, if it is of {@code region}: another Region's is not found. */
    private TaggedResource resolveTaggedResource(String resourceArn, String region) {
        if (resourceArn == null || resourceArn.isBlank()) {
            throw new AwsException("InvalidInputException", "ResourceArn is required", 400);
        }
        if (resourceArn.contains(":registry/")) {
            String name = parseRegistryNameFromArn(resourceArn);
            Supplier<AwsException> notFound = () -> new AwsException("EntityNotFoundException",
                    "Registry not found: " + name, 400);
            requireArnInRegion(resourceArn, region, notFound);
            String key = registryKey(region, name);
            Registry r = registryStore.get(key).orElseThrow(notFound);
            return new TaggedResource() {
                @Override public Map<String, String> getTags() { return r.getTags(); }
                @Override public void setTags(Map<String, String> tags) { r.setTags(tags); }
                @Override public void persist() { registryStore.put(key, r); }
            };
        }
        if (resourceArn.contains(":schema/")) {
            String[] parts = parseSchemaArn(resourceArn);
            Supplier<AwsException> notFound = () -> new AwsException("EntityNotFoundException",
                    "Schema not found: " + parts[0] + "/" + parts[1], 400);
            requireArnInRegion(resourceArn, region, notFound);
            String key = schemaKey(region, parts[0], parts[1]);
            Schema s = schemaStore.get(key).orElseThrow(notFound);
            return new TaggedResource() {
                @Override public Map<String, String> getTags() { return s.getTags(); }
                @Override public void setTags(Map<String, String> tags) { s.setTags(tags); }
                @Override public void persist() { schemaStore.put(key, s); }
            };
        }
        throw new AwsException("InvalidInputException",
                "Resource ARN does not point to a Registry or Schema: " + resourceArn, 400);
    }

    private void validateMetadataKeyValue(String key, String value) {
        if (key == null || key.isBlank()) {
            throw new AwsException("InvalidInputException", "MetadataKey is required", 400);
        }
        if (value == null || value.isBlank()) {
            throw new AwsException("InvalidInputException", "MetadataValue is required", 400);
        }
    }

    private static List<Long> parseVersionsExpression(String expr) {
        SortedSet<Long> versions = new TreeSet<>();
        for (String token : expr.split(",")) {
            token = token.trim();
            if (token.isEmpty()) continue;
            try {
                if (token.contains("-")) {
                    String[] range = token.split("-", 2);
                    long start = Long.parseLong(range[0].trim());
                    long end = Long.parseLong(range[1].trim());
                    if (end < start) {
                        throw new AwsException("InvalidInputException",
                                "Invalid version range: " + token, 400);
                    }
                    // Bound the range before expanding it so a request such as 1-9223372036854775807
                    // is rejected outright instead of materialising every version number.
                    long rangeSize = end - start;
                    if (rangeSize >= MAX_DELETE_SCHEMA_VERSIONS) {
                        throw new AwsException("InvalidInputException",
                                "Versions expression cannot expand to more than "
                                        + MAX_DELETE_SCHEMA_VERSIONS + " versions", 400);
                    }
                    for (long offset = 0; offset <= rangeSize; offset++) {
                        versions.add(start + offset);
                    }
                } else {
                    versions.add(Long.parseLong(token));
                }
            } catch (NumberFormatException e) {
                throw new AwsException("InvalidInputException",
                        "Invalid version expression: " + token, 400);
            }
        }
        if (versions.size() > MAX_DELETE_SCHEMA_VERSIONS) {
            throw new AwsException("InvalidInputException",
                    "Versions expression cannot expand to more than " + MAX_DELETE_SCHEMA_VERSIONS + " versions", 400);
        }
        return new ArrayList<>(versions);
    }

    private static String simpleUnifiedDiff(String labelA, String a, String labelB, String b) {
        if (Objects.equals(a, b)) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("--- ").append(labelA).append('\n');
        sb.append("+++ ").append(labelB).append('\n');
        List<String> linesA = a == null ? List.of() : List.of(a.split("\n", -1));
        List<String> linesB = b == null ? List.of() : List.of(b.split("\n", -1));
        int n = linesA.size();
        int m = linesB.size();
        // Compute LCS lengths.
        int[][] dp = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                if (linesA.get(i).equals(linesB.get(j))) {
                    dp[i][j] = dp[i + 1][j + 1] + 1;
                } else {
                    dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1]);
                }
            }
        }
        int i = 0, j = 0;
        while (i < n && j < m) {
            if (linesA.get(i).equals(linesB.get(j))) {
                sb.append(' ').append(linesA.get(i)).append('\n');
                i++; j++;
            } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                sb.append('-').append(linesA.get(i)).append('\n');
                i++;
            } else {
                sb.append('+').append(linesB.get(j)).append('\n');
                j++;
            }
        }
        while (i < n) {
            sb.append('-').append(linesA.get(i++)).append('\n');
        }
        while (j < m) {
            sb.append('+').append(linesB.get(j++)).append('\n');
        }
        return sb.toString();
    }

    private Schema resolveSchema(SchemaId schemaId, String region) {
        if (schemaId == null) {
            throw new AwsException("InvalidInputException", "SchemaId is required", 400);
        }
        String registryName;
        String schemaName;
        if (schemaId.getSchemaArn() != null && !schemaId.getSchemaArn().isBlank()) {
            String[] parsed = parseSchemaArn(schemaId.getSchemaArn());
            requireArnInRegion(schemaId.getSchemaArn(), region, () -> new AwsException("EntityNotFoundException",
                    "Schema is not found. " + parsed[0] + "/" + parsed[1], 400));
            registryName = parsed[0];
            schemaName = parsed[1];
        } else {
            schemaName = schemaId.getSchemaName();
            if (schemaName == null || schemaName.isBlank()) {
                throw new AwsException("InvalidInputException",
                        "SchemaId requires SchemaArn or SchemaName", 400);
            }
            String requested = schemaId.getRegistryName();
            if (requested == null || requested.isBlank()) {
                Registry reg = getRegistry(null, region);
                registryName = reg.getRegistryName();
            } else {
                registryName = requested;
                if (registryStore.get(registryKey(region, registryName)).isEmpty()) {
                    throw new AwsException("EntityNotFoundException",
                            "Registry not found: " + registryName, 400);
                }
            }
        }
        String key = schemaKey(region, registryName, schemaName);
        return schemaStore.get(key)
                .orElseThrow(() -> new AwsException("EntityNotFoundException",
                        "Schema is not found. " + registryName + "/" + schemaName, 400));
    }

    private String[] parseSchemaArn(String arn) {
        int idx = arn.indexOf("schema/");
        if (idx < 0) {
            throw new AwsException("InvalidInputException", "Invalid schema ARN: " + arn, 400);
        }
        String tail = arn.substring(idx + "schema/".length());
        int slash = tail.indexOf('/');
        if (slash < 0 || slash == tail.length() - 1) {
            throw new AwsException("InvalidInputException", "Invalid schema ARN: " + arn, 400);
        }
        return new String[] { tail.substring(0, slash), tail.substring(slash + 1) };
    }

    private List<String> orderedDefinitions(String schemaKey) {
        NavigableMap<Long, String> byNumber = versionByNumber.get(schemaKey);
        if (byNumber == null) {
            return List.of();
        }
        List<String> defs = new ArrayList<>(byNumber.size());
        for (String id : byNumber.values()) {
            versionStore.get(id).ifPresent(v -> defs.add(v.getSchemaDefinition()));
        }
        return defs;
    }

    private List<Registry> sortedRegistries(String region) {
        String prefix = registryKey(region, "");
        List<Registry> registries = new ArrayList<>(registryStore.scan(k -> k.startsWith(prefix)));
        registries.sort(Comparator.comparing(Registry::getRegistryName,
                Comparator.nullsLast(String::compareTo)));
        return registries;
    }

    private List<Schema> sortedSchemas(String prefix) {
        List<Schema> schemas = new ArrayList<>(schemaStore.scan(k -> k.startsWith(prefix)));
        schemas.sort(Comparator.comparing(Schema::getSchemaName,
                Comparator.nullsLast(String::compareTo)));
        return schemas;
    }

    private static <T> Page<T> paginate(List<T> all, Integer maxResults, String nextToken) {
        int limit = maxResults == null ? DEFAULT_MAX_RESULTS : maxResults;
        if (limit < 1 || limit > MAX_MAX_RESULTS) {
            throw new AwsException("InvalidInputException",
                    "MaxResults must be between 1 and " + MAX_MAX_RESULTS, 400);
        }
        int start = 0;
        if (nextToken != null && !nextToken.isBlank()) {
            try {
                start = Integer.parseInt(nextToken);
            } catch (NumberFormatException e) {
                throw new AwsException("InvalidInputException", "Invalid NextToken", 400);
            }
            if (start < 0 || start > all.size()) {
                throw new AwsException("InvalidInputException", "Invalid NextToken", 400);
            }
        }
        int end = Math.min(start + limit, all.size());
        String newToken = end < all.size() ? String.valueOf(end) : null;
        return new Page<>(List.copyOf(all.subList(start, end)), newToken);
    }

    private void validateCheckpointVersionExists(Schema schema, long checkpointVersionNumber) {
        if (checkpointVersionNumber < 1) {
            throw new AwsException("InvalidInputException", "Schema checkpoint version must be at least 1", 400);
        }
        String key = schemaKey(schema);
        NavigableMap<Long, String> byNumber = versionByNumber.get(key);
        if (byNumber == null || !byNumber.containsKey(checkpointVersionNumber)) {
            throw new AwsException("EntityNotFoundException",
                    "Schema version " + checkpointVersionNumber + " not found for " + key, 400);
        }
    }

    private int deleteSchemaByKey(String key, Schema schema) {
        int versionsDeleted = 0;
        NavigableMap<Long, String> byNumber = versionByNumber.get(key);
        if (byNumber != null) {
            for (String versionId : new ArrayList<>(byNumber.values())) {
                versionStore.delete(versionId);
                metadataStore.delete(versionId);
                versionsDeleted++;
            }
        }
        versionByNumber.remove(key);
        versionByDefinitionHash.remove(key);
        schemaStore.delete(key);
        return versionsDeleted;
    }

    /** The version by that id with its schema, if its schema is of {@code region}. */
    public Optional<VersionWithSchema> findSchemaVersion(String schemaVersionId, String region) {
        return versionStore.get(schemaVersionId)
                .filter(version -> region.equals(regionResolver.regionOf(version.getSchemaArn())))
                .flatMap(version -> {
                    String[] parts = parseSchemaArn(version.getSchemaArn());
                    return schemaStore.get(schemaKey(region, parts[0], parts[1]))
                            .map(schema -> new VersionWithSchema(version, schema));
                });
    }

    private Schema schemaForVersion(SchemaVersion version) {
        String[] parts = parseSchemaArn(version.getSchemaArn());
        String key = schemaKey(regionResolver.regionOf(version.getSchemaArn()), parts[0], parts[1]);
        return schemaStore.get(key)
                .orElseThrow(() -> new AwsException("EntityNotFoundException",
                        "Schema not found for version: " + version.getSchemaVersionId(), 400));
    }

    private void indexVersion(String schemaKey, SchemaVersion version) {
        versionByNumber
                .computeIfAbsent(schemaKey, k -> new ConcurrentSkipListMap<>())
                .put(version.getVersionNumber(), version.getSchemaVersionId());
        String hash = canonicalHash(version.getSchemaDefinition(), version.getDataFormat());
        versionByDefinitionHash
                .computeIfAbsent(schemaKey, k -> new ConcurrentHashMap<>())
                .putIfAbsent(hash, version.getSchemaVersionId());
    }

    private void rebuildVersionIndexes() {
        versionByNumber.clear();
        versionByDefinitionHash.clear();
        Map<String, String> arnToSchemaKey = new HashMap<>();
        for (Schema s : schemaStore.scan(k -> true)) {
            arnToSchemaKey.put(s.getSchemaArn(), schemaKey(s));
        }
        List<SchemaVersion> versions = new ArrayList<>(versionStore.scan(k -> true));
        versions.sort(Comparator.comparing(SchemaVersion::getVersionNumber));
        for (SchemaVersion v : versions) {
            String schemaKey = arnToSchemaKey.get(v.getSchemaArn());
            if (schemaKey == null) {
                continue;
            }
            indexVersion(schemaKey, v);
        }
    }

    private static String canonicalHash(String definition, String dataFormat) {
        String canonical;
        try {
            canonical = SchemaCompatibilityChecker.canonicalize(definition, dataFormat);
        } catch (RuntimeException e) {
            canonical = definition;
        }
        return Digests.sha256Hex(canonical);
    }

    private Registry autoCreateDefaultRegistry(String region) {
        Registry registry = new Registry(DEFAULT_REGISTRY_NAME);
        registry.setRegistryArn(buildRegistryArn(region, DEFAULT_REGISTRY_NAME));
        registryStore.put(registryKey(region, DEFAULT_REGISTRY_NAME), registry);
        LOG.infov("Auto-created default Glue Registry");
        return registry;
    }

    String resolveRegistryName(RegistryId registryId) {
        if (registryId == null) {
            return DEFAULT_REGISTRY_NAME;
        }
        if (registryId.getRegistryArn() != null && !registryId.getRegistryArn().isBlank()) {
            return parseRegistryNameFromArn(registryId.getRegistryArn());
        }
        if (registryId.getRegistryName() != null && !registryId.getRegistryName().isBlank()) {
            return registryId.getRegistryName();
        }
        return DEFAULT_REGISTRY_NAME;
    }

    private String parseRegistryNameFromArn(String arn) {
        int slash = arn.indexOf("registry/");
        if (slash < 0) {
            throw new AwsException("InvalidInputException", "Invalid registry ARN: " + arn, 400);
        }
        String name = arn.substring(slash + "registry/".length());
        if (name.isBlank()) {
            throw new AwsException("InvalidInputException", "Invalid registry ARN: " + arn, 400);
        }
        return name;
    }

    private String buildRegistryArn(String region, String name) {
        return regionResolver.buildArn("glue", region, "registry/" + name);
    }

    private String buildSchemaArn(String region, String registryName, String schemaName) {
        return regionResolver.buildArn("glue", region, "schema/" + registryName + "/" + schemaName);
    }

    /** A registry's key: registries are Regional, so it holds their Region and name. */
    private static String registryKey(String region, String registryName) {
        return region + KEY_SEPARATOR + registryName;
    }

    /** A schema's key: its registry's key, then the schema's name. */
    private static String schemaKey(String region, String registryName, String schemaName) {
        return registryKey(region, registryName) + ":" + schemaName;
    }

    /** A stored schema's key, in the Region its ARN names. */
    private String schemaKey(Schema schema) {
        return schemaKey(regionResolver.regionOf(schema.getSchemaArn()), schema.getRegistryName(),
                schema.getSchemaName());
    }

    /** The version by that id, if its schema is of {@code region}: another Region's is not found. */
    private SchemaVersion versionIn(String schemaVersionId, String region) {
        return versionStore.get(schemaVersionId)
                .filter(version -> region.equals(regionResolver.regionOf(version.getSchemaArn())))
                .orElseThrow(() -> new AwsException("EntityNotFoundException",
                        "Schema version not found: " + schemaVersionId, 400));
    }

    /** Refuses an ARN naming another Region: registries and schemas are Regional, so it names none here. */
    private void requireArnInRegion(String arn, String region, Supplier<AwsException> notFound) {
        if (arn != null && !arn.isBlank() && !region.equals(regionResolver.regionOf(arn))) {
            throw notFound.get();
        }
    }

    /**
     * Moves the registries and schemas stored before they were keyed by Region, under their bare name or
     * {@code registry:schema}, onto the key of the Region their ARN names. Every Region saw every registry then, so a
     * schema could be created in another Region than its registry: that registry gets a copy in the schema's Region,
     * which the schema then names, so it still has its registry there.
     */
    private void migrateLegacyKeys() {
        // Records stored before are in the factory's account stores, the only stores production has.
        if (!(registryStore instanceof AccountAwareStorageBackend<Registry> registryAccounts)
                || !(schemaStore instanceof AccountAwareStorageBackend<Schema> schemaAccounts)) {
            return;
        }
        Map<String, AccountEntry<Registry>> registries = new HashMap<>();
        for (AccountEntry<Registry> registry : registryAccounts.scanAllAccountEntries(LEGACY_KEY)) {
            registries.put(registry.accountId() + "/" + registry.value().getRegistryName(), registry);
        }
        List<AccountEntry<Schema>> renamed = new ArrayList<>();
        for (AccountEntry<Schema> entry : schemaAccounts.scanAllAccountEntries(LEGACY_KEY)) {
            Schema schema = entry.value();
            String region = regionResolver.regionOf(schema.getSchemaArn());
            AccountEntry<Registry> registry = registries.get(entry.accountId() + "/" + schema.getRegistryName());
            if (registry == null || region.equals(regionResolver.regionOf(registry.value().getRegistryArn()))) {
                continue;
            }
            String key = registryKey(region, schema.getRegistryName());
            Registry copy = getInAccount(registryStore, entry.accountId(), key)
                    .orElseGet(() -> copyIn(registry.value(), region, entry.accountId()));
            putInAccount(registryStore, entry.accountId(), key, copy);
            schema.setRegistryArn(copy.getRegistryArn());
            // A record already under the new key is the newer one, which the move keeps.
            if (getInAccount(schemaStore, entry.accountId(), schemaKey(schema)).isEmpty()) {
                renamed.add(entry);
            }
        }
        registryAccounts.migrateLegacyEntriesInAllAccounts(LEGACY_KEY,
                registry -> registryKey(regionResolver.regionOf(registry.getRegistryArn()),
                        registry.getRegistryName()));
        schemaAccounts.migrateLegacyEntriesInAllAccounts(LEGACY_KEY, this::schemaKey);
        // Written once moved, under the new key: a schema stored before accounts prefixed keys would otherwise
        // leave its unprefixed record beside a second legacy one.
        for (AccountEntry<Schema> entry : renamed) {
            putInAccount(schemaStore, entry.accountId(), schemaKey(entry.value()), entry.value());
        }
    }

    /** {@code registry} as a registry of {@code region}, in {@code accountId}, its ARN naming that Region. */
    private Registry copyIn(Registry registry, String region, String accountId) {
        Registry copy = StorageJson.copy(registry);
        copy.setRegistryArn(regionResolver.buildArn("glue", region, accountId, "registry/" + registry.getRegistryName()));
        return copy;
    }

    private static final Predicate<String> LEGACY_KEY = key -> !key.contains(KEY_SEPARATOR);

    private void validateName(String name, String field) {
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidInputException", field + " is required", 400);
        }
        if (name.length() > NAME_MAX_LENGTH) {
            throw new AwsException("InvalidInputException", field + " exceeds " + NAME_MAX_LENGTH + " characters", 400);
        }
        if (!NAME_PATTERN.matcher(name).matches()) {
            throw new AwsException("InvalidInputException",
                    field + " must match " + NAME_PATTERN.pattern(), 400);
        }
    }

    private void validateDataFormat(String dataFormat) {
        if (dataFormat == null || !DATA_FORMATS.contains(dataFormat)) {
            throw new AwsException("InvalidInputException",
                    "DataFormat must be one of " + DATA_FORMATS, 400);
        }
    }

    private void validateCompatibility(String compatibility) {
        if (!COMPATIBILITY_MODES.contains(compatibility)) {
            throw new AwsException("InvalidInputException",
                    "Compatibility must be one of " + COMPATIBILITY_MODES, 400);
        }
    }

    private void validateDefinitionRequired(String definition) {
        if (definition == null || definition.isBlank()) {
            throw new AwsException("InvalidInputException", "SchemaDefinition is required", 400);
        }
        if (definition.length() > MAX_SCHEMA_DEFINITION_LENGTH) {
            throw new AwsException("InvalidInputException",
                    "SchemaDefinition exceeds " + MAX_SCHEMA_DEFINITION_LENGTH + " characters", 400);
        }
    }
}
