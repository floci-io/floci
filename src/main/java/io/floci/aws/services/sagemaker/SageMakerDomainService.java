package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.sagemaker.model.SageMakerDomainEntities.DomainResource;
import io.floci.aws.services.sagemaker.model.SageMakerDomainEntities.UserProfileResource;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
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
import java.util.function.ToLongFunction;
import java.util.regex.Pattern;

import static io.floci.aws.core.storage.AccountAwareStorageBackend.deleteInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.getInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.putInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.scanInAccount;

@ApplicationScoped
public class SageMakerDomainService {
    private static final Pattern RESOURCE_NAME = Pattern.compile("[a-zA-Z0-9](-*[a-zA-Z0-9]){0,62}");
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
        validateResourceName(name, "DomainName");
        String authMode = SageMakerService.required(request, "AuthMode");
        if (!"IAM".equals(authMode) && !"SSO".equals(authMode)) {
            throw SageMakerService.validation("AuthMode must be IAM or SSO");
        }
        if (!request.path("DefaultUserSettings").isObject()) {
            throw SageMakerService.validation("DefaultUserSettings is required");
        }
        validateTagList(request, false);
        validateDomainOptions(request);
        String accessType = SageMakerService.text(request, "AppNetworkAccessType");
        validateSubnetIds(request);
        if ("VpcOnly".equals(accessType)) {
            validateVpcOnly(SageMakerService.text(request, "VpcId"), strings(request.path("SubnetIds")));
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
        domain.appNetworkAccessType = accessType == null ? "PublicInternetOnly" : accessType;
        domain.homeEfsFileSystemKmsKeyId = SageMakerService.text(request, "HomeEfsFileSystemKmsKeyId");
        domain.kmsKeyId = SageMakerService.text(request, "KmsKeyId");
        domain.appSecurityGroupManagement = SageMakerService.text(request, "AppSecurityGroupManagement");
        domain.homeEfsFileSystemCreation = defaultValue(request, "HomeEfsFileSystemCreation", "Enabled");
        domain.tagPropagation = defaultValue(request, "TagPropagation", "DISABLED");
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

    public synchronized ObjectNode describeDomain(JsonNode request, String region) {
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
        validateDomainOptions(request);
        validateSubnetIds(request);
        String accessType = defaultValue(request, "AppNetworkAccessType", domain.appNetworkAccessType);
        String vpcId = defaultValue(request, "VpcId", domain.vpcId);
        List<String> subnetIds = request.path("SubnetIds").isMissingNode()
                ? domain.subnetIds : strings(request.path("SubnetIds"));
        if ("VpcOnly".equals(accessType)) {
            validateVpcOnly(vpcId, subnetIds);
        }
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

    public synchronized ObjectNode listDomains(JsonNode request, String region) {
        String account = regionResolver.getAccountId();
        List<DomainResource> ordered = accountDomains(account, region).stream()
                .sorted(Comparator.comparingLong((DomainResource domain) -> domain.creationTime)
                        .thenComparing(domain -> domain.domainId)).toList();
        return page(request, account, region, "ListDomains", "", ordered, domain -> domain.domainId,
                domain -> domain.creationTime, false,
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
        validateResourceName(name, "UserProfileName");
        DomainResource domain = domain(account, region, domainId)
                .orElseThrow(() -> SageMakerService.validation("Domain [" + domainId + "] does not exist"));
        validateSignOnFields(request, domain.authMode);
        validateTagList(request, false);
        Optional<UserProfileResource> existing = profile(account, region, domainId, name);
        if (existing.isPresent()) {
            throw new AwsException("ResourceInUse", "User profile already exists: "
                    + existing.get().userProfileArn, 400);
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
        mergeSettings(profile.userSettings, request.path("UserSettings"));
        profile.tags = SageMakerService.tagsFromList(request.path("Tags"));
        putInAccount(profiles, account, profileKey(region, domainId, name), profile);
        ObjectNode out = mapper.createObjectNode();
        out.put("UserProfileArn", profile.userProfileArn);
        return out;
    }

    public synchronized ObjectNode describeUserProfile(JsonNode request, String region) {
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

    public synchronized ObjectNode listUserProfiles(JsonNode request, String region) {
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
        ToLongFunction<UserProfileResource> sortValue = "CreationTime".equals(sortBy)
                ? profile -> profile.creationTime : profile -> profile.lastModifiedTime;
        return page(request, account, region, "ListUserProfiles", scope, ordered,
                profile -> profile.domainId + "/" + profile.userProfileName, sortValue,
                "Descending".equals(sortOrder),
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
        boolean domain = AwsArnUtils.isArnFor(arn, "sagemaker", "domain");
        boolean userProfile = AwsArnUtils.isArnFor(arn, "sagemaker", "user-profile");
        if (!domain && !userProfile) {
            return false;
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String resource = parsed.resource();
        int slash = resource.indexOf('/');
        if (slash != parsed.resourceType().length()) {
            return false;
        }
        String path = parsed.resourceAfterType();
        int profileSlash = path.indexOf('/');
        if (path.isEmpty() || (domain && profileSlash >= 0)
                || (userProfile && (profileSlash < 1 || profileSlash == path.length() - 1
                || profileSlash != path.lastIndexOf('/')))) {
            return false;
        }
        return parsed.partition().equals(AwsRegions.partitionFor(parsed.region()));
    }

    public synchronized Optional<String> resolveStoredArn(String arn) {
        if (!supportsArn(arn) || !AwsArnUtils.isArnFor(arn, "sagemaker", "user-profile")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.accountId().equals(regionResolver.getAccountId())
                || !parsed.region().equals(regionResolver.getRegion())) {
            return Optional.empty();
        }
        String path = parsed.resourceAfterType();
        int separator = path.indexOf('/');
        if (separator < 1 || separator == path.length() - 1 || separator != path.lastIndexOf('/')) {
            return Optional.empty();
        }
        return profile(parsed.accountId(), parsed.region(), path.substring(0, separator),
                path.substring(separator + 1)).map(profile -> profile.userProfileArn);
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
        validateTagList(request, true);
        TagTarget target = requiredTagTarget(request, region);
        Map<String, String> tags = target.tags().orElseThrow(() ->
                new AwsException("ResourceNotFound", "SageMaker resource not found", 400));
        Map<String, String> additions = SageMakerService.tagsFromList(request.path("Tags"));
        if (additions.keySet().stream().filter(key -> !tags.containsKey(key)).count() + tags.size() > 50) {
            throw SageMakerService.validation("Resource cannot have more than 50 tags");
        }
        tags.putAll(additions);
        target.persist();
        ObjectNode out = mapper.createObjectNode();
        out.set("Tags", tagsArray(tags));
        return out;
    }

    public synchronized ObjectNode listTags(JsonNode request, String region) {
        JsonNode maxResults = request.path("MaxResults");
        if (!maxResults.isMissingNode() && !maxResults.isNull()
                && (!maxResults.isIntegralNumber() || !JsonNodes.canConvertToInt(maxResults)
                || JsonNodes.asInt(maxResults, 0) < 50)) {
            throw SageMakerService.validation("MaxResults must be at least 50");
        }
        TagTarget target = requiredTagTarget(request, region);
        Map<String, String> tags = target.tags().orElseThrow(() ->
                new AwsException("ResourceNotFound", "SageMaker resource not found", 400));
        List<Map.Entry<String, String>> ordered = tags.entrySet().stream()
                .sorted(Map.Entry.comparingByKey()).toList();
        String namespace = String.join(":", "ListTags", target.account(), region,
                Base64Url.encode(SageMakerService.required(request, "ResourceArn")));
        PaginatedResult<Map.Entry<String, String>> page = Pagination.paginate(ordered,
                Map.Entry::getKey, 50, SageMakerService.text(request, "NextToken"), namespace,
                ignored -> SageMakerService.validation("Invalid NextToken."));
        ObjectNode out = mapper.createObjectNode();
        ArrayNode result = mapper.createArrayNode();
        for (Map.Entry<String, String> tag : page.items()) {
            ObjectNode entry = mapper.createObjectNode();
            entry.put("Key", tag.getKey());
            entry.put("Value", tag.getValue());
            result.add(entry);
        }
        out.set("Tags", result);
        if (page.nextToken() != null) {
            out.put("NextToken", page.nextToken());
        }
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
        if (AwsArnUtils.isArnFor(arn, "sagemaker", "domain")) {
            return new TagTarget(parsed.accountId(), parsed.region(), "domain",
                    parsed.resourceAfterType(), null);
        }
        String path = parsed.resourceAfterType();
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
                                List<T> ordered, Function<T, String> idOf, ToLongFunction<T> valueOf,
                                boolean descending, Function<T, ObjectNode> render,
                                String itemsField) {
        int max = maxResults(request);
        String token = SageMakerService.text(request, "NextToken");
        if (token != null && token.isEmpty()) {
            throw SageMakerService.validation("Invalid NextToken.");
        }
        String namespace = String.join(":", operation, account, region, Base64Url.encode(scope));
        PaginatedResult<T> page = Pagination.paginate(ordered,
                value -> String.format(Locale.ROOT, "%019d:%s", valueOf.applyAsLong(value), idOf.apply(value)),
                max, token, namespace, ignored -> SageMakerService.validation("Invalid NextToken."),
                descending ? Comparator.reverseOrder() : Comparator.naturalOrder());
        ArrayNode items = mapper.createArrayNode();
        for (T value : page.items()) {
            items.add(render.apply(value));
        }
        ObjectNode out = mapper.createObjectNode();
        out.set(itemsField, items);
        if (page.nextToken() != null) {
            out.put("NextToken", page.nextToken());
        }
        return out;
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
                .orElseThrow(() -> new AwsException("ResourceNotFound", "User profile not found: "
                        + arn(region, account, "user-profile/" + domainId + "/" + name), 400));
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

    private static void validateResourceName(String name, String field) {
        if (!RESOURCE_NAME.matcher(name).matches()) {
            throw SageMakerService.validation(field + " is invalid");
        }
    }

    private static void validateDomainOptions(JsonNode request) {
        validateOption(request, "AppNetworkAccessType", List.of("PublicInternetOnly", "VpcOnly"));
        validateOption(request, "AppSecurityGroupManagement", List.of("Service", "Customer"));
        validateOption(request, "HomeEfsFileSystemCreation", List.of("Enabled", "Disabled"));
        validateOption(request, "TagPropagation", List.of("ENABLED", "DISABLED"));
    }

    private static void validateOption(JsonNode request, String field, List<String> values) {
        String value = SageMakerService.text(request, field);
        if (value != null && !values.contains(value)) {
            throw SageMakerService.validation(field + " is invalid");
        }
    }

    private static void validateVpcOnly(String vpcId, List<String> subnetIds) {
        if (vpcId == null || vpcId.isBlank() || subnetIds.isEmpty()) {
            throw SageMakerService.validation("VpcOnly requires VpcId and SubnetIds");
        }
    }

    private static void validateSubnetIds(JsonNode request) {
        JsonNode ids = request.path("SubnetIds");
        if (!ids.isMissingNode() && !ids.isNull()
                && (!ids.isArray() || ids.size() < 1 || ids.size() > 16)) {
            throw SageMakerService.validation("SubnetIds must contain 1 to 16 items");
        }
    }

    private static void validateSignOnFields(JsonNode request, String authMode) {
        String identifier = SageMakerService.text(request, "SingleSignOnUserIdentifier");
        String value = SageMakerService.text(request, "SingleSignOnUserValue");
        if ("SSO".equals(authMode)) {
            if (!"UserName".equals(identifier) || value == null || value.isBlank()) {
                throw SageMakerService.validation("SSO user profile requires UserName and SingleSignOnUserValue");
            }
        } else if (identifier != null || value != null) {
            throw SageMakerService.validation("IAM user profile cannot specify single sign-on fields");
        }
    }

    private static void validateTagList(JsonNode request, boolean required) {
        JsonNode tags = request.path("Tags");
        if (tags.isMissingNode() || tags.isNull()) {
            if (required) {
                throw SageMakerService.validation("Tags is required");
            }
        } else if (!tags.isArray() || tags.size() > 50) {
            throw SageMakerService.validation("Tags must contain at most 50 items");
        }
    }

    private static String defaultValue(JsonNode request, String field, String fallback) {
        String value = SageMakerService.text(request, field);
        return value == null ? fallback : value;
    }

    private static void putIfPresent(ObjectNode out, String key, String value) {
        if (value != null) {
            out.put(key, value);
        }
    }
}
