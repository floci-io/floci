package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.sagemaker.model.SageMakerDomainEntities.DomainResource;
import io.floci.aws.services.sagemaker.model.SageMakerDomainEntities.UserProfileResource;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import static io.floci.aws.core.storage.AccountAwareStorageBackend.deleteInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.getInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.putInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.scanInAccount;

@ApplicationScoped
public class SageMakerDomainService {
    private final StorageBackend<String, DomainResource> domains;
    private final StorageBackend<String, UserProfileResource> profiles;
    private final RegionResolver regionResolver;
    private final ObjectMapper mapper;
    private final Clock clock;

    @Inject
    public SageMakerDomainService(StorageFactory storageFactory, RegionResolver regionResolver, ObjectMapper mapper) {
        this(storageFactory.create("sagemaker", "sagemaker-domains.json",
                        new TypeReference<Map<String, DomainResource>>() {}),
                storageFactory.create("sagemaker", "sagemaker-user-profiles.json",
                        new TypeReference<Map<String, UserProfileResource>>() {}),
                regionResolver, mapper, Clock.systemUTC());
    }

    SageMakerDomainService(StorageBackend<String, DomainResource> domains,
                           StorageBackend<String, UserProfileResource> profiles,
                           RegionResolver regionResolver, ObjectMapper mapper, Clock clock) {
        this.domains = domains;
        this.profiles = profiles;
        this.regionResolver = regionResolver;
        this.mapper = mapper;
        this.clock = clock;
    }

    public synchronized ObjectNode createDomain(JsonNode request, String region) {
        String name = SageMakerService.required(request, "DomainName");
        String authMode = SageMakerService.required(request, "AuthMode");
        if (!"IAM".equals(authMode) && !"SSO".equals(authMode)) {
            throw SageMakerService.validation("AuthMode must be IAM or SSO");
        }
        if (!request.path("DefaultUserSettings").isObject()) {
            throw SageMakerService.validation("DefaultUserSettings is required");
        }
        String account = regionResolver.getAccountId();
        if (accountDomains(account, region).stream().anyMatch(domain -> name.equals(domain.domainName))) {
            throw new AwsException("ResourceInUse", "Domain already exists: " + name, 400);
        }
        DomainResource domain = new DomainResource();
        do {
            domain.domainId = "d-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        } while (domain(account, region, domain.domainId).isPresent());
        domain.domainArn = arn(region, account, "domain/" + domain.domainId);
        domain.domainName = name;
        domain.authMode = authMode;
        domain.status = "InService";
        domain.creationTime = clock.millis();
        domain.lastModifiedTime = domain.creationTime;
        domain.region = region;
        domain.accountId = account;
        domain.vpcId = SageMakerService.text(request, "VpcId");
        domain.subnetIds = strings(request.path("SubnetIds"));
        domain.appNetworkAccessType = SageMakerService.text(request, "AppNetworkAccessType");
        domain.homeEfsFileSystemKmsKeyId = SageMakerService.text(request, "HomeEfsFileSystemKmsKeyId");
        domain.kmsKeyId = SageMakerService.text(request, "KmsKeyId");
        domain.appSecurityGroupManagement = SageMakerService.text(request, "AppSecurityGroupManagement");
        domain.homeEfsFileSystemCreation = SageMakerService.text(request, "HomeEfsFileSystemCreation");
        domain.tagPropagation = SageMakerService.text(request, "TagPropagation");
        domain.defaultUserSettings = SageMakerService.map(request.path("DefaultUserSettings"));
        domain.domainSettings = SageMakerService.map(request.path("DomainSettings"));
        domain.defaultSpaceSettings = SageMakerService.map(request.path("DefaultSpaceSettings"));
        domain.tags = SageMakerService.tagsFromList(request.path("Tags"));
        putInAccount(domains, account, domainKey(region, domain.domainId), domain);
        ObjectNode out = mapper.createObjectNode();
        out.put("DomainArn", domain.domainArn);
        out.put("DomainId", domain.domainId);
        return out;
    }

    public ObjectNode describeDomain(JsonNode request, String region) {
        String id = SageMakerService.required(request, "DomainId");
        DomainResource domain = requireDomain(regionResolver.getAccountId(), region, id);
        ObjectNode out = mapper.createObjectNode();
        out.put("DomainArn", domain.domainArn);
        out.put("DomainId", domain.domainId);
        out.put("DomainName", domain.domainName);
        out.put("Status", domain.status);
        out.put("CreationTime", EpochSeconds.fromMillis(domain.creationTime));
        out.put("LastModifiedTime", EpochSeconds.fromMillis(domain.lastModifiedTime));
        out.put("AuthMode", domain.authMode);
        out.set("DefaultUserSettings", mapper.valueToTree(domain.defaultUserSettings));
        if (!domain.domainSettings.isEmpty()) {
            out.set("DomainSettings", mapper.valueToTree(domain.domainSettings));
        }
        if (!domain.defaultSpaceSettings.isEmpty()) {
            out.set("DefaultSpaceSettings", mapper.valueToTree(domain.defaultSpaceSettings));
        }
        if (!domain.subnetIds.isEmpty()) {
            out.set("SubnetIds", mapper.valueToTree(domain.subnetIds));
        }
        putIfPresent(out, "VpcId", domain.vpcId);
        putIfPresent(out, "AppNetworkAccessType", domain.appNetworkAccessType);
        putIfPresent(out, "HomeEfsFileSystemKmsKeyId", domain.homeEfsFileSystemKmsKeyId);
        putIfPresent(out, "KmsKeyId", domain.kmsKeyId);
        putIfPresent(out, "AppSecurityGroupManagement", domain.appSecurityGroupManagement);
        putIfPresent(out, "HomeEfsFileSystemCreation", domain.homeEfsFileSystemCreation);
        putIfPresent(out, "TagPropagation", domain.tagPropagation);
        return out;
    }

    public synchronized ObjectNode updateDomain(JsonNode request, String region) {
        String account = regionResolver.getAccountId();
        String id = SageMakerService.required(request, "DomainId");
        DomainResource domain = requireDomain(account, region, id);
        mergeSettings(domain.defaultUserSettings, request.path("DefaultUserSettings"));
        JsonNode domainSettings = request.path("DomainSettingsForUpdate");
        if (domainSettings.isObject()) {
            Map<String, Object> updates = SageMakerService.map(domainSettings);
            if (updates.containsKey("RStudioServerProDomainSettingsForUpdate")) {
                updates.put("RStudioServerProDomainSettings",
                        updates.remove("RStudioServerProDomainSettingsForUpdate"));
            }
            domain.domainSettings.putAll(updates);
        }
        mergeSettings(domain.defaultSpaceSettings, request.path("DefaultSpaceSettings"));
        if (!request.path("SubnetIds").isMissingNode()) {
            domain.subnetIds = strings(request.path("SubnetIds"));
        }
        if (!request.path("VpcId").isMissingNode()) {
            domain.vpcId = SageMakerService.text(request, "VpcId");
        }
        if (!request.path("AppSecurityGroupManagement").isMissingNode()) {
            domain.appSecurityGroupManagement = SageMakerService.text(request, "AppSecurityGroupManagement");
        }
        if (!request.path("AppNetworkAccessType").isMissingNode()) {
            domain.appNetworkAccessType = SageMakerService.text(request, "AppNetworkAccessType");
        }
        if (!request.path("TagPropagation").isMissingNode()) {
            domain.tagPropagation = SageMakerService.text(request, "TagPropagation");
        }
        if (!request.path("HomeEfsFileSystemCreation").isMissingNode()) {
            domain.homeEfsFileSystemCreation = SageMakerService.text(request, "HomeEfsFileSystemCreation");
        }
        domain.lastModifiedTime = clock.millis();
        putInAccount(domains, account, domainKey(region, id), domain);
        ObjectNode out = mapper.createObjectNode();
        out.put("DomainArn", domain.domainArn);
        return out;
    }

    public synchronized ObjectNode deleteDomain(JsonNode request, String region) {
        String account = regionResolver.getAccountId();
        String id = SageMakerService.required(request, "DomainId");
        requireDomain(account, region, id);
        if (!domainProfiles(account, region, id).isEmpty()) {
            throw new AwsException("ResourceInUse", "Domain has user profiles: " + id, 400);
        }
        deleteInAccount(domains, account, domainKey(region, id));
        return mapper.createObjectNode();
    }

    public ObjectNode listDomains(JsonNode request, String region) {
        String account = regionResolver.getAccountId();
        List<DomainResource> ordered = accountDomains(account, region).stream()
                .sorted(Comparator.comparingLong((DomainResource domain) -> domain.creationTime)
                        .thenComparing(domain -> domain.domainId)).toList();
        return page(request, account, region, "ListDomains", "", ordered, domain -> domain.domainId,
                domain -> {
                    ObjectNode out = mapper.createObjectNode();
                    out.put("DomainArn", domain.domainArn);
                    out.put("DomainId", domain.domainId);
                    out.put("DomainName", domain.domainName);
                    out.put("Status", domain.status);
                    out.put("CreationTime", EpochSeconds.fromMillis(domain.creationTime));
                    out.put("LastModifiedTime", EpochSeconds.fromMillis(domain.lastModifiedTime));
                    return out;
                }, "Domains");
    }

    public synchronized ObjectNode createUserProfile(JsonNode request, String region) {
        String account = regionResolver.getAccountId();
        String domainId = SageMakerService.required(request, "DomainId");
        String name = SageMakerService.required(request, "UserProfileName");
        DomainResource domain = requireDomain(account, region, domainId);
        if (profile(account, region, domainId, name).isPresent()) {
            throw new AwsException("ResourceInUse", "User profile already exists: " + name, 400);
        }
        UserProfileResource profile = new UserProfileResource();
        profile.domainId = domainId;
        profile.userProfileName = name;
        profile.userProfileArn = arn(region, account, "user-profile/" + domainId + "/" + name);
        profile.status = "InService";
        profile.creationTime = clock.millis();
        profile.lastModifiedTime = profile.creationTime;
        profile.region = region;
        profile.accountId = account;
        profile.singleSignOnUserIdentifier = SageMakerService.text(request, "SingleSignOnUserIdentifier");
        profile.singleSignOnUserValue = SageMakerService.text(request, "SingleSignOnUserValue");
        profile.userSettings = new LinkedHashMap<>(domain.defaultUserSettings);
        mergeSettings(profile.userSettings, request.path("UserSettings"));
        profile.tags = SageMakerService.tagsFromList(request.path("Tags"));
        putInAccount(profiles, account, profileKey(region, domainId, name), profile);
        ObjectNode out = mapper.createObjectNode();
        out.put("UserProfileArn", profile.userProfileArn);
        return out;
    }

    public ObjectNode describeUserProfile(JsonNode request, String region) {
        String account = regionResolver.getAccountId();
        String domainId = SageMakerService.required(request, "DomainId");
        String name = SageMakerService.required(request, "UserProfileName");
        UserProfileResource profile = requireProfile(account, region, domainId, name);
        ObjectNode out = mapper.createObjectNode();
        out.put("DomainId", profile.domainId);
        out.put("UserProfileArn", profile.userProfileArn);
        out.put("UserProfileName", profile.userProfileName);
        out.put("Status", profile.status);
        out.put("CreationTime", EpochSeconds.fromMillis(profile.creationTime));
        out.put("LastModifiedTime", EpochSeconds.fromMillis(profile.lastModifiedTime));
        out.set("UserSettings", mapper.valueToTree(profile.userSettings));
        putIfPresent(out, "SingleSignOnUserIdentifier", profile.singleSignOnUserIdentifier);
        putIfPresent(out, "SingleSignOnUserValue", profile.singleSignOnUserValue);
        return out;
    }

    public synchronized ObjectNode updateUserProfile(JsonNode request, String region) {
        String account = regionResolver.getAccountId();
        String domainId = SageMakerService.required(request, "DomainId");
        String name = SageMakerService.required(request, "UserProfileName");
        UserProfileResource profile = requireProfile(account, region, domainId, name);
        mergeSettings(profile.userSettings, request.path("UserSettings"));
        profile.lastModifiedTime = clock.millis();
        putInAccount(profiles, account, profileKey(region, domainId, name), profile);
        ObjectNode out = mapper.createObjectNode();
        out.put("UserProfileArn", profile.userProfileArn);
        return out;
    }

    public synchronized ObjectNode deleteUserProfile(JsonNode request, String region) {
        String account = regionResolver.getAccountId();
        String domainId = SageMakerService.required(request, "DomainId");
        String name = SageMakerService.required(request, "UserProfileName");
        requireProfile(account, region, domainId, name);
        deleteInAccount(profiles, account, profileKey(region, domainId, name));
        return mapper.createObjectNode();
    }

    public ObjectNode listUserProfiles(JsonNode request, String region) {
        String account = regionResolver.getAccountId();
        String domainId = SageMakerService.text(request, "DomainIdEquals");
        String nameContains = SageMakerService.text(request, "UserProfileNameContains");
        String sortBy = SageMakerService.text(request, "SortBy");
        String sortOrder = SageMakerService.text(request, "SortOrder");
        sortBy = sortBy == null ? "CreationTime" : sortBy;
        sortOrder = sortOrder == null ? "Ascending" : sortOrder;
        if (!List.of("CreationTime", "LastModifiedTime").contains(sortBy)
                || !List.of("Ascending", "Descending").contains(sortOrder)) {
            throw SageMakerService.validation("Invalid user profile sort option");
        }
        Comparator<UserProfileResource> comparator = "CreationTime".equals(sortBy)
                ? Comparator.comparingLong((UserProfileResource profile) -> profile.creationTime)
                : Comparator.comparingLong((UserProfileResource profile) -> profile.lastModifiedTime);
        comparator = comparator.thenComparing(profile -> profile.domainId)
                .thenComparing(profile -> profile.userProfileName);
        if ("Descending".equals(sortOrder)) {
            comparator = comparator.reversed();
        }
        List<UserProfileResource> ordered = scanInAccount(profiles, account, key -> key.startsWith(region + "::"))
                .stream().filter(profile -> domainId == null || domainId.equals(profile.domainId))
                .filter(profile -> nameContains == null || profile.userProfileName.contains(nameContains))
                .sorted(comparator).toList();
        String scope = String.join("|", domainId == null ? "" : domainId, nameContains == null ? "" : nameContains,
                sortBy, sortOrder);
        return page(request, account, region, "ListUserProfiles", scope, ordered,
                profile -> profile.domainId + "/" + profile.userProfileName,
                profile -> {
                    ObjectNode out = mapper.createObjectNode();
                    out.put("DomainId", profile.domainId);
                    out.put("UserProfileName", profile.userProfileName);
                    out.put("Status", profile.status);
                    out.put("CreationTime", EpochSeconds.fromMillis(profile.creationTime));
                    out.put("LastModifiedTime", EpochSeconds.fromMillis(profile.lastModifiedTime));
                    return out;
                }, "UserProfiles");
    }

    public boolean supportsArn(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "sagemaker")) {
            return false;
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.resource().startsWith("domain/") && !parsed.resource().startsWith("user-profile/")) {
            return false;
        }
        return parsed.partition().equals(AwsRegions.partitionFor(parsed.region()));
    }

    public synchronized Map<String, String> storedTags(String arn) {
        if (!supportsArn(arn)) {
            return Map.of();
        }
        TagTarget target = tagTarget(arn);
        if (!regionResolver.getAccountId().equals(target.account())) {
            return Map.of();
        }
        return target.tags().<Map<String, String>>map(LinkedHashMap::new).orElse(Map.of());
    }

    public synchronized ObjectNode addTags(JsonNode request, String region) {
        TagTarget target = requiredTagTarget(request, region);
        Map<String, String> tags = target.tags().orElseThrow(() ->
                new AwsException("ResourceNotFound", "SageMaker resource not found", 400));
        tags.putAll(SageMakerService.tagsFromList(request.path("Tags")));
        target.persist();
        ObjectNode out = mapper.createObjectNode();
        out.set("Tags", tagsArray(tags));
        return out;
    }

    public ObjectNode listTags(JsonNode request, String region) {
        TagTarget target = requiredTagTarget(request, region);
        Map<String, String> tags = target.tags().orElseThrow(() ->
                new AwsException("ResourceNotFound", "SageMaker resource not found", 400));
        ObjectNode out = mapper.createObjectNode();
        out.set("Tags", tagsArray(tags));
        return out;
    }

    public synchronized ObjectNode deleteTags(JsonNode request, String region) {
        TagTarget target = requiredTagTarget(request, region);
        Map<String, String> tags = target.tags().orElseThrow(() ->
                new AwsException("ResourceNotFound", "SageMaker resource not found", 400));
        request.path("TagKeys").forEach(key -> tags.remove(JsonNodes.asText(key)));
        target.persist();
        return mapper.createObjectNode();
    }

    private ArrayNode tagsArray(Map<String, String> tags) {
        ArrayNode out = mapper.createArrayNode();
        tags.forEach((key, value) -> {
            ObjectNode tag = mapper.createObjectNode();
            tag.put("Key", key);
            tag.put("Value", value);
            out.add(tag);
        });
        return out;
    }

    private TagTarget requiredTagTarget(JsonNode request, String region) {
        String arn = SageMakerService.required(request, "ResourceArn");
        if (!supportsArn(arn)) {
            throw SageMakerService.validation("ResourceArn is invalid");
        }
        TagTarget target = tagTarget(arn);
        if (!regionResolver.getAccountId().equals(target.account()) || !region.equals(target.region)) {
            throw new AwsException("ResourceNotFound", "SageMaker resource not found", 400);
        }
        return target;
    }

    private TagTarget tagTarget(String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String resource = parsed.resource();
        if (resource.startsWith("domain/")) {
            return new TagTarget(parsed.accountId(), parsed.region(), "domain",
                    resource.substring("domain/".length()), null);
        }
        String path = resource.substring("user-profile/".length());
        int slash = path.indexOf('/');
        if (slash < 1 || slash == path.length() - 1) {
            throw SageMakerService.validation("ResourceArn is invalid");
        }
        return new TagTarget(parsed.accountId(), parsed.region(), "user-profile",
                path.substring(0, slash), path.substring(slash + 1));
    }

    private final class TagTarget {
        private final String account;
        private final String region;
        private final String kind;
        private final String domainId;
        private final String profileName;

        private TagTarget(String account, String region, String kind, String domainId, String profileName) {
            this.account = account;
            this.region = region;
            this.kind = kind;
            this.domainId = domainId;
            this.profileName = profileName;
        }

        private String account() {
            return account;
        }

        private Optional<Map<String, String>> tags() {
            if ("domain".equals(kind)) {
                return getInAccount(domains, account, domainKey(region, domainId)).map(domain -> domain.tags);
            }
            return getInAccount(profiles, account, profileKey(region, domainId, profileName))
                    .map(profile -> profile.tags);
        }

        private void persist() {
            if ("domain".equals(kind)) {
                getInAccount(domains, account, domainKey(region, domainId))
                        .ifPresent(domain -> putInAccount(domains, account, domainKey(region, domainId), domain));
            } else {
                getInAccount(profiles, account, profileKey(region, domainId, profileName))
                        .ifPresent(profile -> putInAccount(profiles, account,
                                profileKey(region, domainId, profileName), profile));
            }
        }
    }

    private <T> ObjectNode page(JsonNode request, String account, String region, String operation, String scope,
                                List<T> ordered, Function<T, String> idOf, Function<T, ObjectNode> render,
                                String itemsField) {
        int max = maxResults(request);
        String token = SageMakerService.text(request, "NextToken");
        int start = 0;
        if (token != null) {
            String last = decodeToken(token, operation, account, region, scope);
            for (int i = 0; i < ordered.size(); i++) {
                if (last.equals(idOf.apply(ordered.get(i)))) {
                    start = i + 1;
                    break;
                }
            }
            if (start == 0) {
                throw SageMakerService.validation("Invalid NextToken.");
            }
        }
        ArrayNode items = mapper.createArrayNode();
        int end = Math.min(start + max, ordered.size());
        for (int i = start; i < end; i++) {
            items.add(render.apply(ordered.get(i)));
        }
        ObjectNode out = mapper.createObjectNode();
        out.set(itemsField, items);
        if (end < ordered.size()) {
            out.put("NextToken", encodeToken(operation, account, region, scope, idOf.apply(ordered.get(end - 1))));
        }
        return out;
    }

    private String encodeToken(String operation, String account, String region, String scope, String last) {
        ObjectNode cursor = mapper.createObjectNode();
        cursor.put("operation", operation);
        cursor.put("account", account);
        cursor.put("region", region);
        cursor.put("scope", scope);
        cursor.put("last", last);
        return Base64Url.encode(cursor.toString());
    }

    private String decodeToken(String token, String operation, String account, String region, String scope) {
        try {
            JsonNode cursor = mapper.readTree(Base64Url.decode(token));
            if (!operation.equals(SageMakerService.text(cursor, "operation"))
                    || !account.equals(SageMakerService.text(cursor, "account"))
                    || !region.equals(SageMakerService.text(cursor, "region"))
                    || !scope.equals(SageMakerService.text(cursor, "scope"))) {
                throw SageMakerService.validation("Invalid NextToken.");
            }
            return SageMakerService.required(cursor, "last");
        } catch (IllegalArgumentException | JacksonException e) {
            throw SageMakerService.validation("Invalid NextToken.");
        }
    }

    private static int maxResults(JsonNode request) {
        JsonNode value = request.path("MaxResults");
        if (value.isMissingNode() || value.isNull()) {
            return 10;
        }
        if (!value.isIntegralNumber() || !JsonNodes.canConvertToInt(value)) {
            throw SageMakerService.validation("MaxResults must be between 1 and 100.");
        }
        int max = JsonNodes.asInt(value, 0);
        if (max < 1 || max > 100) {
            throw SageMakerService.validation("MaxResults must be between 1 and 100.");
        }
        return max;
    }

    private DomainResource requireDomain(String account, String region, String id) {
        return domain(account, region, id)
                .orElseThrow(() -> new AwsException("ResourceNotFound", "Domain not found: " + id, 400));
    }

    private UserProfileResource requireProfile(String account, String region, String domainId, String name) {
        return profile(account, region, domainId, name)
                .orElseThrow(() -> new AwsException("ResourceNotFound", "User profile not found: " + name, 400));
    }

    private Optional<DomainResource> domain(String account, String region, String id) {
        return getInAccount(domains, account, domainKey(region, id));
    }

    private Optional<UserProfileResource> profile(String account, String region, String domainId, String name) {
        return getInAccount(profiles, account, profileKey(region, domainId, name));
    }

    private List<DomainResource> accountDomains(String account, String region) {
        return scanInAccount(domains, account, key -> key.startsWith(region + "::"));
    }

    private List<UserProfileResource> domainProfiles(String account, String region, String domainId) {
        return scanInAccount(profiles, account, key -> key.startsWith(region + "::" + domainId + "::"));
    }

    private String arn(String region, String account, String resource) {
        return AwsArnUtils.Arn.of("sagemaker", region, account, resource).toString();
    }

    private static String domainKey(String region, String id) {
        return region + "::" + id;
    }

    private static String profileKey(String region, String domainId, String name) {
        return region + "::" + domainId + "::" + name.toLowerCase(Locale.ROOT);
    }

    private static List<String> strings(JsonNode values) {
        List<String> result = new ArrayList<>();
        if (values.isArray()) {
            values.forEach(value -> result.add(JsonNodes.asText(value)));
        }
        return result;
    }

    private static void mergeSettings(Map<String, Object> settings, JsonNode changes) {
        if (changes.isObject()) {
            settings.putAll(SageMakerService.map(changes));
        }
    }

    private static void putIfPresent(ObjectNode out, String key, String value) {
        if (value != null) {
            out.put(key, value);
        }
    }
}
