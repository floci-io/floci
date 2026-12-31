package io.floci.aws.services.controltower;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.UuidShapes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.controltower.model.EnabledBaseline;
import io.floci.aws.services.controltower.model.LandingZone;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Control Tower landing-zone and baseline emulation, backed by the configured Floci storage mode.
 *
 * <p>Pre-seeds exactly one active landing zone on first read (lazy seed) so LZA's Prepare stage
 * never observes an empty {@code ListLandingZones} result — an empty list is LZA's create-path
 * trigger. {@link #updateLandingZone} is a
 * reconciliation sink: it stores whatever manifest LZA sends and reports success, so any mismatch
 * between the seed and LZA's computed config self-heals on the first {@code UpdateLandingZone}
 * call rather than failing.
 */
@ApplicationScoped
public class ControlTowerService {

    static final String LANDING_ZONE_VERSION = "4.0";
    static final String LANDING_ZONE_ID = "FLOCISEEDEDLZ1";
    static final String STATUS_ACTIVE = "ACTIVE";
    static final String DRIFT_IN_SYNC = "IN_SYNC";
    static final String OP_SUCCEEDED = "SUCCEEDED";
    static final String OP_FAILED = "FAILED";
    private static final String OP_TYPE_UPDATE = "UPDATE";
    private static final String OP_TYPE_CREATE = "CREATE";
    private static final String OP_TYPE_DELETE = "DELETE";
    private static final String OP_TYPE_RESET = "RESET";
    private static final String OP_TYPE_BASELINE_ENABLED = "ENABLE_BASELINE";
    private static final String OP_TYPE_BASELINE_DISABLED = "DISABLE_BASELINE";
    private static final String OP_TYPE_BASELINE_UPDATE = "UPDATE_ENABLED_BASELINE";
    private static final String OP_TYPE_BASELINE_RESET = "RESET_ENABLED_BASELINE";
    private static final String IDENTITY_CENTER_BASELINE_NAME = "IdentityCenterBaseline";
    private static final String IDENTITY_CENTER_BASELINE_ID = "LN25R72TTG6IGPTQ";
    private static final String IDENTITY_CENTER_ENABLED_BASELINE_ID = "FLOCIIDCBASELINE1";
    private static final String IDENTITY_CENTER_BASELINE_VERSION = "1.0";
    private static final String CONTROL_TOWER_BASELINE_ID = "17BSJV3IGJ2QSGA2";
    private static final String CONFIG_BASELINE_NAME = "ConfigBaseline";
    private static final String CONFIG_BASELINE_ID = "FLOCICONFIGBASELINE";

    // Static baseline catalog. Only `name` is load-bearing (LZA matches case-insensitively on
    // name at register-organizational-unit/index.ts:109-111 and :502); ids are fixed for
    // determinism. Baseline arns are region-qualified with an empty account field, like real CT.
    private static final List<BaselineCatalogEntry> BASELINE_CATALOG = List.of(
            new BaselineCatalogEntry("AWSControlTowerBaseline", CONTROL_TOWER_BASELINE_ID,
                    "Sets up resources to govern an OU."),
            new BaselineCatalogEntry(CONFIG_BASELINE_NAME, CONFIG_BASELINE_ID,
                    "Sets up AWS Config resources for an organizational unit."),
            new BaselineCatalogEntry(IDENTITY_CENTER_BASELINE_NAME, IDENTITY_CENTER_BASELINE_ID,
                    "Sets up resources shared for IAM Identity Center access."),
            new BaselineCatalogEntry("AuditBaseline", "J8HX46AHS5MIKQPD",
                    "Sets up resources for the audit account."),
            new BaselineCatalogEntry("LogArchiveBaseline", "3WFXIAO9KPBTB5TE",
                    "Sets up resources for the log archive account."));

    private final StorageBackend<String, LandingZone> landingZoneStore;
    private final StorageBackend<String, EnabledBaseline> enabledBaselineStore;
    private final OrganizationsService organizationsService;
    private final ControlTowerControlService controlService;
    private final boolean seedLandingZone;
    // In memory on purpose: pollers within one pipeline run are the only consumers.
    private final OperationLedgers<Operation> operations = new OperationLedgers<>();

    @Inject
    public ControlTowerService(StorageFactory storageFactory, OrganizationsService organizationsService,
                               ControlTowerControlService controlService, EmulatorConfig config) {
        this(
                storageFactory.create(
                        "controltower",
                        "controltower-landing-zones.json",
                        new TypeReference<Map<String, LandingZone>>() {
                        }),
                storageFactory.create(
                        "controltower",
                        "controltower-enabled-baselines.json",
                        new TypeReference<Map<String, EnabledBaseline>>() {
                        }),
                organizationsService,
                controlService,
                config.services().controltower().seedLandingZone());
    }

    ControlTowerService(
            StorageBackend<String, LandingZone> landingZoneStore,
            StorageBackend<String, EnabledBaseline> enabledBaselineStore,
            ControlTowerControlService controlService) {
        this(landingZoneStore, enabledBaselineStore, null, controlService, true);
    }

    ControlTowerService(
            StorageBackend<String, LandingZone> landingZoneStore,
            StorageBackend<String, EnabledBaseline> enabledBaselineStore,
            OrganizationsService organizationsService,
            ControlTowerControlService controlService,
            boolean seedLandingZone) {
        this.landingZoneStore = landingZoneStore;
        this.enabledBaselineStore = enabledBaselineStore;
        this.organizationsService = organizationsService;
        this.controlService = controlService;
        this.seedLandingZone = seedLandingZone;
    }

    public synchronized LandingZone getOrSeedLandingZone(String accountId, String region) {
        Optional<LandingZone> existing = landingZoneStore.get(region);
        if (existing.isPresent()) {
            return existing.get();
        }
        LandingZone seeded = SeededLandingZoneFactory.create(accountId, region);
        landingZoneStore.put(region, seeded);
        return seeded;
    }

    public synchronized List<LandingZone> listLandingZones(String accountId, String region) {
        if (seedLandingZone) {
            return List.of(getOrSeedLandingZone(accountId, region));
        }
        return landingZoneStore.get(region).map(List::of).orElseGet(List::of);
    }

    /**
     * Resolves the landing zone a read/reconcile request names, seeding first so a fresh
     * account+region still answers with its deterministic ARN. Delete and reset deliberately do
     * NOT go through here: they must report a missing landing zone rather than re-seeding one.
     */
    private LandingZone requireSeededLandingZone(
            String accountId, String region, String landingZoneIdentifier) {
        LandingZone landingZone = seedLandingZone
                ? getOrSeedLandingZone(accountId, region)
                : landingZoneStore.get(region).orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Landing zone not found: " + landingZoneIdentifier, 404));
        if (!matchesIdentifier(landingZone, landingZoneIdentifier)) {
            throw new AwsException("ResourceNotFoundException",
                    "Landing zone not found: " + landingZoneIdentifier, 404);
        }
        return landingZone;
    }

    /**
     * Matches the full ARN or the landing zone id (the last ARN segment). The AWS Terraform
     * provider stores the id and sends it as landingZoneIdentifier on read, update and delete.
     */
    private static boolean matchesIdentifier(LandingZone landingZone, String landingZoneIdentifier) {
        String arn = landingZone.getArn();
        return arn.equals(landingZoneIdentifier) || arn.endsWith("/" + landingZoneIdentifier);
    }

    public synchronized CreateLandingZoneResult createLandingZone(
            String accountId, String region, JsonNode request) {
        requireObject(request, "Request body");
        JsonNode manifest = request.get("manifest");
        if (manifest == null || !manifest.isObject()) {
            throw validation("manifest must be a JSON object.");
        }
        String version = requireText(request, "version");
        if (!version.matches("^\\d+\\.\\d+$") || version.length() < 3 || version.length() > 10) {
            throw validation("version must be a valid landing zone version.");
        }
        Map<String, String> tags = ControlTowerTags.fromRequest(request.get("tags"));
        if (landingZoneStore.get(region).isPresent()) {
            throw new AwsException("ConflictException",
                    "Updating or deleting the resource can cause an inconsistent state.", 409);
        }

        String arn = AwsArnUtils.Arn.of("controltower", region, accountId, "landingzone/" + shortId()).toString();
        LandingZone landingZone = new LandingZone(
                arn, version, version, STATUS_ACTIVE, DRIFT_IN_SYNC, manifest, null);
        landingZone.setTags(tags);
        landingZoneStore.put(region, landingZone);
        String operationIdentifier = UUID.randomUUID().toString();
        recordOperation(accountId, region, operationIdentifier, OP_TYPE_CREATE);
        return new CreateLandingZoneResult(arn, operationIdentifier);
    }

    /**
     * The tags of the landing zone whose ARN is {@code arn}, held for {@code accountId} in {@code region}: read in
     * place, a landing zone stored before storage was account-aware included, and matched on the whole ARN. Nothing is
     * seeded here, so a Region whose landing zone was never read holds no tags. {@link ControlTowerStoredResourceArns}
     * asks it.
     */
    public Map<String, String> storedLandingZoneTags(String accountId, String region, String arn) {
        return AccountAwareStorageBackend.readInAccount(landingZoneStore, accountId, region)
                .filter(landingZone -> arn.equals(landingZone.getArn()))
                .map(LandingZone::getTags)
                .<Map<String, String>>map(LinkedHashMap::new)
                .orElse(Map.of());
    }

    public synchronized Map<String, String> listLandingZoneTags(String accountId, String region, String arn) {
        Map<String, String> tags = requireSeededLandingZone(accountId, region, arn).getTags();
        return tags == null ? Map.of() : tags;
    }

    public synchronized void tagLandingZone(String accountId, String region, String arn, Map<String, String> tags) {
        LandingZone landingZone = requireSeededLandingZone(accountId, region, arn);
        Map<String, String> merged = new LinkedHashMap<>(listLandingZoneTags(accountId, region, arn));
        merged.putAll(tags);
        ControlTowerTags.validate(merged);
        landingZone.setTags(merged);
        landingZoneStore.put(region, landingZone);
    }

    public synchronized void untagLandingZone(String accountId, String region, String arn, List<String> tagKeys) {
        LandingZone landingZone = requireSeededLandingZone(accountId, region, arn);
        Map<String, String> remaining = new LinkedHashMap<>(listLandingZoneTags(accountId, region, arn));
        tagKeys.forEach(remaining::remove);
        landingZone.setTags(remaining);
        landingZoneStore.put(region, landingZone);
    }

    public synchronized LandingZone getLandingZone(String accountId, String region, JsonNode request) {
        requireObject(request, "Request body");
        return requireSeededLandingZone(accountId, region, requireText(request, "landingZoneIdentifier"));
    }

    public synchronized String updateLandingZone(String accountId, String region, JsonNode request) {
        requireObject(request, "Request body");
        String landingZoneIdentifier = requireText(request, "landingZoneIdentifier");
        String version = requireText(request, "version");
        JsonNode manifest = request.get("manifest");
        if (manifest == null || !manifest.isObject()) {
            throw validation("manifest must be a JSON object.");
        }
        List<String> remediationTypes = readRemediationTypes(request);

        LandingZone lz = requireSeededLandingZone(accountId, region, landingZoneIdentifier);
        lz.setVersion(version);
        lz.setManifest(manifest);
        lz.setRemediationTypes(remediationTypes);
        lz.setLatestAvailableVersion(LANDING_ZONE_VERSION);
        lz.setStatus(STATUS_ACTIVE);
        lz.setDriftStatus(DRIFT_IN_SYNC);
        landingZoneStore.put(region, lz);

        String opId = UUID.randomUUID().toString();
        recordOperation(accountId, region, opId, OP_TYPE_UPDATE);
        return opId;
    }

    public synchronized String deleteLandingZone(String accountId, String region, JsonNode request) {
        requireObject(request, "Request body");
        String landingZoneIdentifier = requireText(request, "landingZoneIdentifier");
        LandingZone landingZone = landingZoneStore.get(region)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Landing zone not found: " + landingZoneIdentifier, 404));
        if (!matchesIdentifier(landingZone, landingZoneIdentifier)) {
            throw new AwsException("ResourceNotFoundException",
                    "Landing zone not found: " + landingZoneIdentifier, 404);
        }
        landingZoneStore.delete(region);

        String opId = UUID.randomUUID().toString();
        recordOperation(accountId, region, opId, OP_TYPE_DELETE);
        return opId;
    }

    public synchronized String resetLandingZone(String accountId, String region, JsonNode request) {
        requireObject(request, "Request body");
        String landingZoneIdentifier = requireText(request, "landingZoneIdentifier");
        LandingZone landingZone = landingZoneStore.get(region)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Landing zone not found: " + landingZoneIdentifier, 404));
        if (!matchesIdentifier(landingZone, landingZoneIdentifier)) {
            throw new AwsException("ResourceNotFoundException",
                    "Landing zone not found: " + landingZoneIdentifier, 404);
        }

        String opId = UUID.randomUUID().toString();
        recordOperation(accountId, region, opId, OP_TYPE_RESET);
        return opId;
    }

    public Operation landingZoneOperation(String accountId, String region, String operationIdentifier) {
        validateOperationIdentifier(operationIdentifier);
        Operation recorded = operations.find(accountId, region, operationIdentifier);
        if (recorded == null || !Set.of(OP_TYPE_CREATE, OP_TYPE_UPDATE, OP_TYPE_DELETE, OP_TYPE_RESET)
                .contains(recorded.type())) {
            throw new AwsException("ResourceNotFoundException",
                    "The landing zone operation does not exist or is no longer available.", 404);
        }
        return recorded;
    }

    public ListLandingZoneOperationsResult listLandingZoneOperations(
            String accountId, String region, JsonNode request) {
        requireObject(request, "Request body");
        int maxResults = readLandingZoneOperationsMaxResults(request);
        int start = readNextToken(request);
        Set<String> types = Set.of();
        Set<String> statuses = Set.of();
        JsonNode filter = request.get("filter");
        if (filter != null && !filter.isNull()) {
            requireObject(filter, "filter");
            types = readLandingZoneOperationFilter(filter, "types",
                    Set.of("DELETE", "CREATE", "UPDATE", "RESET"));
            statuses = readLandingZoneOperationFilter(filter, "statuses",
                    Set.of("SUCCEEDED", "FAILED", "IN_PROGRESS"));
        }

        List<LandingZoneOperationSummary> matching = new ArrayList<>();
        for (Operation operation : operations.newestFirst(accountId, region)) {
            String operationType = operation.type();
            if (!Set.of("DELETE", "CREATE", "UPDATE", "RESET").contains(operationType)
                    || (!types.isEmpty() && !types.contains(operationType))) {
                continue;
            }
            if (!statuses.isEmpty() && !statuses.contains(OP_SUCCEEDED)) {
                continue;
            }
            matching.add(new LandingZoneOperationSummary(operation.identifier(), operationType, OP_SUCCEEDED));
        }
        if (start > matching.size()) {
            throw validation("nextToken is invalid.");
        }
        int end = Math.min(start + maxResults, matching.size());
        String nextToken = end < matching.size() ? Integer.toString(end) : null;
        return new ListLandingZoneOperationsResult(matching.subList(start, end), nextToken);
    }

    public List<ObjectNode> listBaselines(String region) {
        List<ObjectNode> baselines = new ArrayList<>(BASELINE_CATALOG.size());
        for (BaselineCatalogEntry entry : BASELINE_CATALOG) {
            baselines.add(entry.toNode(region));
        }
        return baselines;
    }

    public ObjectNode getBaseline(String region, String baselineIdentifier) {
        if (!isArn(baselineIdentifier)) {
            throw validation("baselineIdentifier must be a valid ARN.");
        }
        return requireBaseline(region, baselineIdentifier).toNode(region);
    }

    public synchronized List<EnabledBaseline> listEnabledBaselines(String accountId, String region) {
        return listEnabledBaselines(accountId, region, JsonNodeFactory.instance.objectNode()).enabledBaselines();
    }

    public synchronized ListEnabledBaselinesResult listEnabledBaselines(
            String accountId, String region, JsonNode request) {
        requireObject(request, "Request body");
        migrateLegacyEnabledBaselines(region);
        String prefix = region + "::";
        List<EnabledBaseline> stored = enabledBaselineStore.scan(key -> key.startsWith(prefix));
        reconcileControlTowerGuardrails(accountId, stored);

        List<EnabledBaseline> result = new ArrayList<>(stored.size() + 1);
        if (identityCenterAutoEnabled(accountId, region, stored)) {
            result.add(syntheticIdentityCenterBaseline(accountId, region));
        }
        result.addAll(stored);
        result.sort(Comparator.comparing(EnabledBaseline::getArn, Comparator.nullsFirst(String::compareTo)));

        JsonNode filter = request.get("filter");
        if (filter != null && !filter.isNull()) {
            requireObject(filter, "filter");
            Set<String> baselines = readStringSet(filter, "baselineIdentifiers", 5);
            Set<String> targets = readStringSet(filter, "targetIdentifiers", 5);
            Set<String> parents = readStringSet(filter, "parentIdentifiers", 5);
            Set<String> statuses = readStringSet(filter, "statuses", 1);
            Set<String> driftStatuses = readStringSet(filter, "inheritanceDriftStatuses", 1);
            validateEnumValues(statuses, Set.of("SUCCEEDED", "FAILED", "UNDER_CHANGE"), "statuses");
            validateEnumValues(driftStatuses, Set.of("IN_SYNC", "DRIFTED"), "inheritanceDriftStatuses");
            result.removeIf(entry -> (!baselines.isEmpty() && !baselines.contains(entry.getBaselineIdentifier()))
                    || (!targets.isEmpty() && !targets.contains(entry.getTargetIdentifier()))
                    || (!parents.isEmpty() && !parents.contains(entry.getParentIdentifier()))
                    || (!statuses.isEmpty() && !statuses.contains(entry.getStatus()))
                    || (!driftStatuses.isEmpty() && !driftStatuses.contains(
                            Optional.ofNullable(entry.getDriftStatus()).orElse("IN_SYNC"))));
        }

        boolean includeChildren = readOptionalBoolean(request, "includeChildren");
        if (includeChildren) {
            // Child enabled baselines are not materialized by Floci; the response therefore
            // contains only the parent resources represented by the configured stores.
        }
        int maxResults = readMaxResults(request);
        int offset = readNextToken(request);
        if (offset > result.size()) {
            throw validation("nextToken is invalid.");
        }
        int end = Math.min(result.size(), offset + maxResults);
        String nextToken = end < result.size() ? String.valueOf(end) : null;
        return new ListEnabledBaselinesResult(new ArrayList<>(result.subList(offset, end)), nextToken);
    }

    public synchronized EnabledBaseline getEnabledBaseline(String accountId, String region, String identifier) {
        if (identifier == null || identifier.isBlank() || !isArn(identifier)) {
            throw validation("enabledBaselineIdentifier must be a string.");
        }
        return listEnabledBaselines(accountId, region).stream()
                .filter(entry -> identifier.equals(entry.getArn()))
                .findFirst()
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "The request references a resource that does not exist.", 404));
    }

    private static BaselineCatalogEntry requireBaseline(String region, String baselineIdentifier) {
        return BASELINE_CATALOG.stream()
                .filter(entry -> entry.arn(region).equals(baselineIdentifier))
                .findFirst()
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "The request references a baseline that does not exist.", 404));
    }

    private void requireSupportedBaselineVersion(String region, String baselineIdentifier, String version) {
        String configArn = baselineArn(region, CONFIG_BASELINE_ID);
        String identityArn = baselineArn(region, IDENTITY_CENTER_BASELINE_ID);
        String controlTowerArn = baselineArn(region, CONTROL_TOWER_BASELINE_ID);
        boolean supported = (configArn.equals(baselineIdentifier) && "1.0".equals(version))
                || (identityArn.equals(baselineIdentifier) && "1.0".equals(version))
                || (controlTowerArn.equals(baselineIdentifier) && Set.of("3.0", "4.0", "5.0").contains(version))
                || (!Set.of(configArn, identityArn, controlTowerArn).contains(baselineIdentifier)
                        && version.matches("\\d+\\.\\d+"));
        if (!supported) {
            throw validation("The baseline version must be a valid version matching the \\d+\\.\\d+ pattern and supported by the baseline.");
        }
    }

    private void requireOrganizationalUnitTarget(String accountId, String targetIdentifier) {
        String ouId = organizationalUnitId(targetIdentifier)
                .orElseThrow(() -> validation("targetIdentifier must identify an organizational unit."));
        if (organizationsService != null) {
            try {
                organizationsService.describeOrganizationalUnit(accountId, ouId);
            } catch (AwsException e) {
                throw new AwsException("ResourceNotFoundException",
                        "The target organizational unit does not exist.", 404);
            }
        }
    }

    private static String enabledBaselineKey(String region, String targetIdentifier, String baselineIdentifier) {
        return region + "::" + targetIdentifier + "::" + baselineIdentifier;
    }

    private static String legacyEnabledBaselineKey(String region, String targetIdentifier) {
        return region + "::" + targetIdentifier;
    }

    private void migrateLegacyEnabledBaselines(String region) {
        String prefix = region + "::";
        List<EnabledBaseline> snapshot = enabledBaselineStore.scan(key -> key.startsWith(prefix));
        for (EnabledBaseline baseline : snapshot) {
            if (baseline.getTargetIdentifier() == null || baseline.getBaselineIdentifier() == null) {
                continue;
            }
            String legacyKey = legacyEnabledBaselineKey(region, baseline.getTargetIdentifier());
            EnabledBaseline legacy = enabledBaselineStore.get(legacyKey).orElse(null);
            if (legacy == null) {
                continue;
            }
            String compositeKey = enabledBaselineKey(
                    region, legacy.getTargetIdentifier(), legacy.getBaselineIdentifier());
            if (enabledBaselineStore.get(compositeKey).isEmpty()) {
                enabledBaselineStore.put(compositeKey, legacy);
            }
            enabledBaselineStore.delete(legacyKey);
        }
    }

    private static boolean isIdentityCenterBaseline(String baselineIdentifier) {
        return baselineIdentifier != null && baselineIdentifier.endsWith("/" + IDENTITY_CENTER_BASELINE_ID);
    }

    public synchronized EnableBaselineResult enableBaseline(String accountId, String region, JsonNode request) {
        requireObject(request, "Request body");
        String baselineIdentifier = requireText(request, "baselineIdentifier");
        if (!isArn(baselineIdentifier)) {
            throw validation("baselineIdentifier must be a valid ARN.");
        }
        String baselineVersion = requireText(request, "baselineVersion");
        requireBaselineVersion(baselineVersion);
        String targetIdentifier = requireText(request, "targetIdentifier");
        if (!isArn(targetIdentifier)) {
            throw validation("targetIdentifier must be a valid ARN.");
        }
        JsonNode parameters = request.get("parameters");
        validateParameters(parameters);
        requireBaseline(region, baselineIdentifier);
        requireSupportedBaselineVersion(region, baselineIdentifier, baselineVersion);
        requireOrganizationalUnitTarget(accountId, targetIdentifier);
        migrateLegacyEnabledBaselines(region);

        String key = enabledBaselineKey(region, targetIdentifier, baselineIdentifier);
        if (enabledBaselineStore.get(key).isPresent()) {
            throw new AwsException("ConflictException",
                    "The baseline is already enabled on the specified target.", 409);
        }

        if (isControlTowerOuBaseline(baselineIdentifier)) {
            reconcileControlTowerGuardrails(accountId, targetIdentifier);
        }

        String arn = AwsArnUtils.Arn.of("controltower", region, accountId, "enabledbaseline/" + shortId()).toString();
        String opId = UUID.randomUUID().toString();
        EnabledBaseline value = new EnabledBaseline(
                arn, baselineIdentifier, baselineVersion, targetIdentifier, OP_SUCCEEDED, parameters);
        value.setLastOperationIdentifier(opId);
        enabledBaselineStore.put(key, value);

        recordOperation(accountId, region, opId, OP_TYPE_BASELINE_ENABLED);
        return new EnableBaselineResult(opId, arn);
    }

    /**
     * Disables an enabled baseline. Removing the Control Tower baseline deregisters its organizational unit, which
     * takes the unit's controls away; the operation fails, and the baseline stays, while the unit still holds
     * accounts or a registered unit.
     */
    public synchronized String disableBaseline(String accountId, String region, JsonNode request) {
        requireObject(request, "Request body");
        EnabledBaseline baseline = getEnabledBaseline(
                accountId, region, requireText(request, "enabledBaselineIdentifier"));
        String target = baseline.getTargetIdentifier();
        String opId = UUID.randomUUID().toString();
        String key = enabledBaselineKey(region, target, baseline.getBaselineIdentifier());
        boolean deregisters = isControlTowerOuBaseline(baseline.getBaselineIdentifier());
        String obstacle = deregisters ? deregistrationObstacle(accountId, region, target) : null;
        if (obstacle != null) {
            baseline.setLastOperationIdentifier(opId);
            enabledBaselineStore.put(key, baseline);
            recordOperation(accountId, region,
                    new Operation(opId, OP_TYPE_BASELINE_DISABLED, OP_FAILED, obstacle, Instant.now()));
            return opId;
        }
        enabledBaselineStore.delete(key);
        if (deregisters) {
            removeGovernance(accountId, region, target);
        } else if (isIdentityCenterBaseline(baseline.getBaselineIdentifier())) {
            disableAccessManagement(accountId, region);
        }
        recordOperation(accountId, region, opId, OP_TYPE_BASELINE_DISABLED);
        return opId;
    }

    /** Turns off the landing zone integration that the Identity Center baseline stands for, where there is one. */
    private void disableAccessManagement(String accountId, String region) {
        LandingZone landingZone = seedLandingZone
                ? getOrSeedLandingZone(accountId, region)
                : landingZoneStore.get(region).orElse(null);
        if (landingZone == null) {
            return;
        }
        ObjectNode manifest = (ObjectNode) landingZone.getManifest().deepCopy();
        if (manifest.path("accessManagement") instanceof ObjectNode accessManagement) {
            accessManagement.put("enabled", false);
            landingZone.setManifest(manifest);
            landingZoneStore.put(region, landingZone);
        }
    }

    private String deregistrationObstacle(String accountId, String region, String targetIdentifier) {
        String ouId = organizationalUnitId(targetIdentifier).orElse(null);
        if (organizationsService == null || ouId == null
                || !organizationsService.organizationalUnitExists(accountId, ouId)) {
            return null;
        }
        Set<String> registered = enabledBaselineStore.scan(key -> key.startsWith(region + "::")).stream()
                .filter(baseline -> isControlTowerOuBaseline(baseline.getBaselineIdentifier()))
                .map(baseline -> organizationalUnitId(baseline.getTargetIdentifier()))
                .flatMap(Optional::stream)
                .collect(Collectors.toSet());
        if (organizationsService.hasDescendantOrganizationalUnit(accountId, ouId, registered)) {
            return "Can't perform DisableBaseline on a parent target with governed child OUs";
        }
        if (!organizationsService.listAccountsForParent(accountId, ouId).isEmpty()) {
            return "Can't perform DisableBaseline on an organizational unit that contains accounts";
        }
        return null;
    }

    private void removeGovernance(String accountId, String region, String targetIdentifier) {
        controlService.removeFromTarget(region, targetIdentifier);
        if (organizationsService != null) {
            organizationalUnitId(targetIdentifier).ifPresent(ouId ->
                    organizationsService.removeControlTowerGuardrail(accountId, ouId));
        }
    }

    public synchronized String resetEnabledBaseline(String accountId, String region, String enabledBaselineIdentifier) {
        if (enabledBaselineIdentifier == null || enabledBaselineIdentifier.isBlank() || !isArn(enabledBaselineIdentifier)) {
            throw validation("enabledBaselineIdentifier must be a string.");
        }
        EnabledBaseline baseline = getEnabledBaseline(accountId, region, enabledBaselineIdentifier);
        String opId = UUID.randomUUID().toString();
        baseline.setLastOperationIdentifier(opId);
        String key = enabledBaselineKey(region, baseline.getTargetIdentifier(), baseline.getBaselineIdentifier());
        enabledBaselineStore.put(key, baseline);
        recordOperation(accountId, region, opId, OP_TYPE_BASELINE_RESET);
        return opId;
    }

    public synchronized String updateEnabledBaseline(
            String accountId, String region, JsonNode request) {
        requireObject(request, "Request body");
        String enabledBaselineIdentifier = requireText(request, "enabledBaselineIdentifier");
        if (!isArn(enabledBaselineIdentifier)) {
            throw validation("enabledBaselineIdentifier must be a valid ARN.");
        }
        String baselineVersion = requireText(request, "baselineVersion");
        requireBaselineVersion(baselineVersion);

        EnabledBaseline baseline = getEnabledBaseline(accountId, region, enabledBaselineIdentifier);
        requireSupportedBaselineVersion(region, baseline.getBaselineIdentifier(), baselineVersion);
        JsonNode parameters = request.get("parameters");
        validateParameters(parameters);
        baseline.setBaselineVersion(baselineVersion);
        if (parameters != null && !parameters.isNull()) {
            baseline.setParameters(parameters);
        }
        baseline.setStatus(OP_SUCCEEDED);
        String opId = UUID.randomUUID().toString();
        baseline.setLastOperationIdentifier(opId);
        String key = enabledBaselineKey(region, baseline.getTargetIdentifier(), baseline.getBaselineIdentifier());
        enabledBaselineStore.put(key, baseline);
        recordOperation(accountId, region, opId, OP_TYPE_BASELINE_UPDATE);
        return opId;
    }

    public Operation baselineOperation(String accountId, String region, String operationIdentifier) {
        validateOperationIdentifier(operationIdentifier);
        Operation recorded = operations.find(accountId, region, operationIdentifier);
        if (recorded == null || !Set.of(OP_TYPE_BASELINE_ENABLED, OP_TYPE_BASELINE_DISABLED, OP_TYPE_BASELINE_UPDATE,
                OP_TYPE_BASELINE_RESET).contains(recorded.type())) {
            throw new AwsException("ResourceNotFoundException",
                    "The baseline operation does not exist or is no longer available.", 404);
        }
        return recorded;
    }

    private void reconcileControlTowerGuardrails(String accountId, List<EnabledBaseline> baselines) {
        if (organizationsService == null) {
            return;
        }
        Set<String> ouIds = baselines.stream()
                .filter(baseline -> isControlTowerOuBaseline(baseline.getBaselineIdentifier()))
                .map(EnabledBaseline::getTargetIdentifier)
                .map(ControlTowerService::organizationalUnitId)
                .flatMap(Optional::stream)
                .collect(Collectors.toSet());
        organizationsService.ensureControlTowerGuardrails(accountId, ouIds);
    }

    private void reconcileControlTowerGuardrails(String accountId, String targetIdentifier) {
        if (organizationsService == null) {
            return;
        }
        organizationalUnitId(targetIdentifier).ifPresent(ouId ->
                organizationsService.ensureControlTowerGuardrails(accountId, Set.of(ouId)));
    }

    private static boolean isControlTowerOuBaseline(String baselineIdentifier) {
        return baselineIdentifier != null && baselineIdentifier.endsWith("/" + CONTROL_TOWER_BASELINE_ID);
    }

    private static Optional<String> organizationalUnitId(String targetIdentifier) {
        if (targetIdentifier == null) {
            return Optional.empty();
        }
        String candidate = targetIdentifier.substring(targetIdentifier.lastIndexOf('/') + 1);
        return candidate.startsWith("ou-") ? Optional.of(candidate) : Optional.empty();
    }

    private boolean identityCenterAutoEnabled(String accountId, String region, List<EnabledBaseline> stored) {
        String identityCenterBaselineArn = baselineArn(region, IDENTITY_CENTER_BASELINE_ID);
        boolean alreadyStored = stored.stream()
                .anyMatch(e -> identityCenterBaselineArn.equals(e.getBaselineIdentifier()));
        if (alreadyStored) {
            return false;
        }
        JsonNode manifest = seedLandingZone
                ? getOrSeedLandingZone(accountId, region).getManifest()
                : landingZoneStore.get(region).map(LandingZone::getManifest).orElse(null);
        return manifest != null && JsonNodes.asBoolean(manifest.path("accessManagement").path("enabled"), false);
    }

    private EnabledBaseline syntheticIdentityCenterBaseline(String accountId, String region) {
        LandingZone lz = seedLandingZone
                ? getOrSeedLandingZone(accountId, region)
                : landingZoneStore.get(region)
                        .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Landing zone not found.", 404));
        return new EnabledBaseline(
                AwsArnUtils.Arn.of("controltower", region, accountId,
                        "enabledbaseline/" + IDENTITY_CENTER_ENABLED_BASELINE_ID).toString(),
                baselineArn(region, IDENTITY_CENTER_BASELINE_ID),
                IDENTITY_CENTER_BASELINE_VERSION,
                lz.getArn(),
                OP_SUCCEEDED,
                null);
    }

    private static String baselineArn(String region, String baselineId) {
        return AwsArnUtils.Arn.of("controltower", region, "", "baseline/" + baselineId).toString();
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static Set<String> readStringSet(JsonNode parent, String field, int maxSize) {
        JsonNode value = parent.get(field);
        if (value == null || value.isNull()) {
            return Set.of();
        }
        if (!value.isArray() || value.size() == 0 || value.size() > maxSize) {
            throw validation(field + " must contain between 1 and " + maxSize + " items.");
        }
        Set<String> result = new HashSet<>();
        for (JsonNode item : value) {
            if (!item.isString() || item.stringValue(null).isBlank()) {
                throw validation(field + " must contain strings.");
            }
            if ((field.endsWith("Identifiers") || "baselineIdentifiers".equals(field))
                    && !isArn(item.stringValue(null))) {
                throw validation(field + " must contain ARN values.");
            }
            result.add(item.stringValue(null));
        }
        return result;
    }

    private static boolean readOptionalBoolean(JsonNode parent, String field) {
        JsonNode value = parent.get(field);
        if (value == null || value.isNull()) {
            return false;
        }
        if (!value.isBoolean()) {
            throw validation(field + " must be a boolean.");
        }
        return value.booleanValue(false);
    }

    private static void validateEnumValues(Set<String> values, Set<String> allowed, String field) {
        if (values.stream().anyMatch(value -> !allowed.contains(value))) {
            throw validation(field + " contains an invalid value.");
        }
    }

    private static int readMaxResults(JsonNode request) {
        JsonNode value = request.get("maxResults");
        if (value == null || value.isNull()) {
            return 100;
        }
        if (!value.isIntegralNumber() || JsonNodes.intValue(value) < 5 || JsonNodes.intValue(value) > 100) {
            throw validation("maxResults must be between 5 and 100.");
        }
        return JsonNodes.intValue(value);
    }

    private static int readLandingZoneOperationsMaxResults(JsonNode request) {
        JsonNode value = request.get("maxResults");
        Integer parsed = null;
        if (value != null && !value.isNull()) {
            if (!value.isIntegralNumber()) {
                throw validation("maxResults must be between 1 and 100.");
            }
            parsed = JsonNodes.intValue(value);
        }
        return Pagination.validatePageSize(parsed, 100, 100, "ValidationException",
                "maxResults must be between 1 and 100.");
    }

    private static Set<String> readLandingZoneOperationFilter(
            JsonNode filter, String field, Set<String> allowed) {
        JsonNode value = filter.get(field);
        if (value == null || value.isNull()) {
            return Set.of();
        }
        if (!value.isArray() || value.size() != 1 || !value.get(0).isString()
                || !allowed.contains(value.get(0).stringValue(null))) {
            throw validation(field + " must contain exactly one valid value.");
        }
        return Set.of(value.get(0).stringValue(null));
    }

    private void recordOperation(
            String accountId, String region, String operationIdentifier, String operationType) {
        recordOperation(accountId, region,
                new Operation(operationIdentifier, operationType, OP_SUCCEEDED, null, Instant.now()));
    }

    private void recordOperation(String accountId, String region, Operation operation) {
        operations.record(accountId, region, operation.identifier(), operation);
    }

    private static void validateOperationIdentifier(String operationIdentifier) {
        if (!UuidShapes.matchesLowerCase(operationIdentifier)) {
            throw validation("operationIdentifier must be a UUID.");
        }
    }

    private static int readNextToken(JsonNode request) {
        JsonNode value = request.get("nextToken");
        if (value == null || value.isNull()) {
            return 0;
        }
        if (!value.isString() || value.stringValue(null).isBlank()) {
            throw validation("nextToken must be a non-empty string.");
        }
        try {
            int offset = Integer.parseInt(value.stringValue(null));
            if (offset < 0) {
                throw validation("nextToken is invalid.");
            }
            return offset;
        } catch (NumberFormatException e) {
            throw validation("nextToken is invalid.");
        }
    }

    /**
     * The model pins {@code baselineVersion} to {@code \d+(?:\.\d+){0,2}} with a maximum length of
     * 10, on both EnableBaseline and UpdateEnabledBaseline — the value is stored verbatim, so an
     * unchecked one would persist a version AWS never accepts.
     */
    private static void requireBaselineVersion(String baselineVersion) {
        if (!baselineVersion.matches("^\\d+(?:\\.\\d+){0,2}$") || baselineVersion.length() > 10) {
            throw validation("baselineVersion must be a valid version.");
        }
    }

    private static boolean isArn(String value) {
        return value.length() >= 20 && value.matches("^arn:" + AwsArnUtils.PARTITION_REGEX + "[0-9a-zA-Z_\\-:\\/]+$");
    }

    private static List<String> readRemediationTypes(JsonNode request) {
        if (!request.has("remediationTypes")) {
            return null;
        }
        JsonNode array = request.get("remediationTypes");
        if (array == null || array.isNull()) {
            return null;
        }
        if (!array.isArray()) {
            throw validation("remediationTypes must be an array.");
        }
        // The model pins the list to exactly one element (min 1 / max 1) whose only
        // valid value is INHERITANCE_DRIFT.
        if (array.size() != 1 || !"INHERITANCE_DRIFT".equals(JsonNodes.asText(array.get(0)))) {
            throw validation("remediationTypes must contain exactly one value: INHERITANCE_DRIFT.");
        }
        List<String> values = new ArrayList<>(array.size());
        for (JsonNode value : array) {
            values.add(JsonNodes.asText(value));
        }
        return values;
    }

    private static void validateParameters(JsonNode parameters) {
        if (parameters == null || parameters.isNull()) {
            return;
        }
        if (!parameters.isArray()) {
            throw validation("parameters must be an array.");
        }
        for (JsonNode parameter : parameters) {
            requireObject(parameter, "parameters item");
            requireText(parameter, "key");
            if (!parameter.has("value") || parameter.get("value").isMissingNode()) {
                throw validation("parameters item must include value.");
            }
        }
    }

    private static void requireObject(JsonNode value, String field) {
        if (value == null || !value.isObject()) {
            throw validation(field + " must be a JSON object.");
        }
    }

    private static String requireText(JsonNode parent, String field) {
        JsonNode value = parent.get(field);
        if (value == null || !value.isString()) {
            throw validation(field + " must be a string.");
        }
        return value.stringValue(null);
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    public record CreateLandingZoneResult(String arn, String operationIdentifier) {
    }

    public record EnableBaselineResult(String operationIdentifier, String arn) {
    }

    public record ListEnabledBaselinesResult(List<EnabledBaseline> enabledBaselines, String nextToken) {
    }

    public record ListLandingZoneOperationsResult(
            List<LandingZoneOperationSummary> landingZoneOperations, String nextToken) {
    }

    public record LandingZoneOperationSummary(
            String operationIdentifier, String operationType, String status) {
    }

    /** A finished operation; {@code statusMessage} says why a failed one failed. */
    public record Operation(
            String identifier, String type, String status, String statusMessage, Instant time) {
    }

    private record BaselineCatalogEntry(String name, String id, String description) {
        String arn(String region) {
            return baselineArn(region, id);
        }

        ObjectNode toNode(String region) {
            ObjectNode node = JsonNodeFactory.instance.objectNode();
            node.put("arn", arn(region));
            node.put("name", name);
            node.put("description", description);
            return node;
        }
    }
}
