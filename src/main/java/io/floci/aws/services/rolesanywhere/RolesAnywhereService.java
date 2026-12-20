package io.floci.aws.services.rolesanywhere;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.rolesanywhere.model.AttributeMapping;
import io.floci.aws.services.rolesanywhere.model.Crl;
import io.floci.aws.services.rolesanywhere.model.MappingRule;
import io.floci.aws.services.rolesanywhere.model.NotificationSettingDetail;
import io.floci.aws.services.rolesanywhere.model.Profile;
import io.floci.aws.services.rolesanywhere.model.Source;
import io.floci.aws.services.rolesanywhere.model.SourceData;
import io.floci.aws.services.rolesanywhere.model.Subject;
import io.floci.aws.services.rolesanywhere.model.TrustAnchor;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Control plane cho IAM Roles Anywhere: trust anchors, profiles, attribute mappings,
 * CRLs, subjects, notification settings và tags.
 */
@ApplicationScoped
public class RolesAnywhereService implements Resettable {

    static final String SERVICE = "rolesanywhere";

    private static final int MAX_TAGS = 200;
    private static final int MAX_ROLE_ARNS = 250;
    private static final int MAX_MANAGED_POLICIES = 50;
    private static final int DEFAULT_DURATION_SECONDS = 3600;
    private static final int MIN_DURATION_SECONDS = 900;
    private static final int MAX_DURATION_SECONDS = 43200;
    private static final int DEFAULT_NOTIFICATION_THRESHOLD = 45;
    private static final int MIN_THRESHOLD = 1;
    private static final int MAX_THRESHOLD = 360;
    private static final int DEFAULT_PAGE_SIZE = 100;
    private static final String DEFAULT_CHANNEL = "ALL";
    private static final String EVENT_CA_EXPIRY = "CA_CERTIFICATE_EXPIRY";
    private static final String EVENT_EE_EXPIRY = "END_ENTITY_CERTIFICATE_EXPIRY";

    private static final Pattern RESOURCE_NAME_PATTERN = Pattern.compile("[ a-zA-Z0-9-_]*");
    private static final Set<String> TRUST_ANCHOR_TYPES = Set.of(
            "AWS_ACM_PCA", "CERTIFICATE_BUNDLE", "SELF_SIGNED_REPOSITORY");
    private static final Set<String> NOTIFICATION_EVENTS = Set.of(EVENT_CA_EXPIRY, EVENT_EE_EXPIRY);
    private static final Set<String> NOTIFICATION_CHANNELS = Set.of(DEFAULT_CHANNEL);
    private static final Set<String> CERTIFICATE_FIELDS = Set.of("x509Subject", "x509Issuer", "x509SAN");

    private final AccountAwareStorageBackend<TrustAnchor> trustAnchors;
    private final AccountAwareStorageBackend<Profile> profiles;
    private final AccountAwareStorageBackend<Crl> crls;
    private final AccountAwareStorageBackend<Subject> subjects;
    private final RegionResolver regionResolver;

    @Inject
    public RolesAnywhereService(StorageFactory storageFactory, RegionResolver regionResolver) {
        this(storageFactory.create(SERVICE, "rolesanywhere-trust-anchors.json",
                        new TypeReference<Map<String, TrustAnchor>>() {}),
                storageFactory.create(SERVICE, "rolesanywhere-profiles.json",
                        new TypeReference<Map<String, Profile>>() {}),
                storageFactory.create(SERVICE, "rolesanywhere-crls.json",
                        new TypeReference<Map<String, Crl>>() {}),
                storageFactory.create(SERVICE, "rolesanywhere-subjects.json",
                        new TypeReference<Map<String, Subject>>() {}),
                regionResolver);
    }

    RolesAnywhereService(AccountAwareStorageBackend<TrustAnchor> trustAnchors,
                         AccountAwareStorageBackend<Profile> profiles,
                         AccountAwareStorageBackend<Crl> crls,
                         AccountAwareStorageBackend<Subject> subjects,
                         RegionResolver regionResolver) {
        this.trustAnchors = trustAnchors;
        this.profiles = profiles;
        this.crls = crls;
        this.subjects = subjects;
        this.regionResolver = regionResolver;
    }

    public record Page<T>(List<T> items, String nextToken) {
    }

    // --------------------------------------------------------- trust anchors

    public TrustAnchor createTrustAnchor(JsonNode request, String region) {
        requireObject(request, "Request body");
        String name = validateName(requiredText(request, "name"));
        Source source = parseAndValidateSource(request.get("source"));
        boolean enabled = request.has("enabled") && !request.get("enabled").isNull()
                && request.get("enabled").asBoolean();
        Map<String, String> tags = parseAndValidateTags(request.get("tags"));
        List<NotificationSettingDetail> settings = defaultNotificationSettings();
        if (request.has("notificationSettings") && !request.get("notificationSettings").isNull()) {
            applyNotificationSettings(settings, request.get("notificationSettings"), regionResolver.getAccountId());
        }

        String id = UUID.randomUUID().toString();
        String arn = regionResolver.buildArn(SERVICE, region, "trust-anchor/" + id);
        String now = Instant.now().toString();

        TrustAnchor anchor = new TrustAnchor();
        anchor.setTrustAnchorId(id);
        anchor.setTrustAnchorArn(arn);
        anchor.setName(name);
        anchor.setSource(source);
        anchor.setEnabled(enabled);
        anchor.setCreatedAt(now);
        anchor.setUpdatedAt(now);
        anchor.setNotificationSettings(settings);
        anchor.setTags(tags);

        trustAnchors.put(key(region, id), anchor);
        return anchor;
    }

    public TrustAnchor getTrustAnchor(String trustAnchorId, String region) {
        return requireTrustAnchor(trustAnchorId, region);
    }

    public TrustAnchor updateTrustAnchor(String trustAnchorId, JsonNode request, String region) {
        TrustAnchor anchor = requireTrustAnchor(trustAnchorId, region);
        requireObject(request, "Request body");
        if (hasNonNull(request, "name")) {
            anchor.setName(validateName(request.get("name").asString()));
        }
        if (hasNonNull(request, "source")) {
            anchor.setSource(parseAndValidateSource(request.get("source")));
        }
        anchor.setUpdatedAt(Instant.now().toString());
        trustAnchors.put(key(region, trustAnchorId), anchor);
        return anchor;
    }

    public TrustAnchor deleteTrustAnchor(String trustAnchorId, String region) {
        TrustAnchor anchor = requireTrustAnchor(trustAnchorId, region);
        trustAnchors.delete(key(region, trustAnchorId));
        return anchor;
    }

    public TrustAnchor enableTrustAnchor(String trustAnchorId, String region) {
        TrustAnchor anchor = requireTrustAnchor(trustAnchorId, region);
        anchor.setEnabled(true);
        anchor.setUpdatedAt(Instant.now().toString());
        trustAnchors.put(key(region, trustAnchorId), anchor);
        return anchor;
    }

    public TrustAnchor disableTrustAnchor(String trustAnchorId, String region) {
        TrustAnchor anchor = requireTrustAnchor(trustAnchorId, region);
        anchor.setEnabled(false);
        anchor.setUpdatedAt(Instant.now().toString());
        trustAnchors.put(key(region, trustAnchorId), anchor);
        return anchor;
    }

    public Page<TrustAnchor> listTrustAnchors(String region, Integer pageSize, String nextToken) {
        List<TrustAnchor> all = listByRegion(trustAnchors, region,
                Comparator.comparing(TrustAnchor::getTrustAnchorId));
        return paginate(all, pageSize, nextToken);
    }

    public TrustAnchor putNotificationSettings(JsonNode request, String region) {
        requireObject(request, "Request body");
        String trustAnchorId = requiredText(request, "trustAnchorId");
        TrustAnchor anchor = requireTrustAnchor(trustAnchorId, region);
        if (!request.has("notificationSettings") || !request.get("notificationSettings").isArray()) {
            throw validation("notificationSettings is required");
        }
        List<NotificationSettingDetail> settings = new ArrayList<>(anchor.getNotificationSettings());
        applyNotificationSettings(settings, request.get("notificationSettings"), regionResolver.getAccountId());
        anchor.setNotificationSettings(settings);
        anchor.setUpdatedAt(Instant.now().toString());
        trustAnchors.put(key(region, trustAnchorId), anchor);
        return anchor;
    }

    public TrustAnchor resetNotificationSettings(JsonNode request, String region) {
        requireObject(request, "Request body");
        String trustAnchorId = requiredText(request, "trustAnchorId");
        TrustAnchor anchor = requireTrustAnchor(trustAnchorId, region);
        if (!request.has("notificationSettingKeys") || !request.get("notificationSettingKeys").isArray()) {
            throw validation("notificationSettingKeys is required");
        }
        List<NotificationSettingDetail> settings = new ArrayList<>(anchor.getNotificationSettings());
        String defaultConfiguredBy = ServicePrincipals.of(SERVICE);
        for (JsonNode keyNode : request.get("notificationSettingKeys")) {
            String event = validateEvent(requiredText(keyNode, "event"));
            String channel = hasNonNull(keyNode, "channel")
                    ? validateChannel(keyNode.get("channel").asString())
                    : DEFAULT_CHANNEL;
            int idx = findNotificationSettingIndex(settings, event, channel);
            NotificationSettingDetail resetValue = new NotificationSettingDetail(
                    true, event, DEFAULT_NOTIFICATION_THRESHOLD, channel, defaultConfiguredBy);
            if (idx >= 0) {
                settings.set(idx, resetValue);
            } else {
                settings.add(resetValue);
            }
        }
        anchor.setNotificationSettings(settings);
        anchor.setUpdatedAt(Instant.now().toString());
        trustAnchors.put(key(region, trustAnchorId), anchor);
        return anchor;
    }

    // -------------------------------------------------------------- profiles

    public Profile createProfile(JsonNode request, String region) {
        requireObject(request, "Request body");
        String name = validateName(requiredText(request, "name"));
        List<String> roleArns = parseStringList(request, "roleArns", true, MAX_ROLE_ARNS);
        List<String> managedPolicyArns = parseStringList(request, "managedPolicyArns", false, MAX_MANAGED_POLICIES);
        int durationSeconds = hasNonNull(request, "durationSeconds")
                ? validateDuration(request.get("durationSeconds").asInt())
                : DEFAULT_DURATION_SECONDS;
        boolean enabled = hasNonNull(request, "enabled") && request.get("enabled").asBoolean();
        boolean requireInstanceProperties = hasNonNull(request, "requireInstanceProperties")
                && request.get("requireInstanceProperties").asBoolean();
        boolean acceptRoleSessionName = hasNonNull(request, "acceptRoleSessionName")
                && request.get("acceptRoleSessionName").asBoolean();
        String sessionPolicy = hasNonNull(request, "sessionPolicy") ? request.get("sessionPolicy").asString() : null;
        Map<String, String> tags = parseAndValidateTags(request.get("tags"));

        String id = UUID.randomUUID().toString();
        String arn = regionResolver.buildArn(SERVICE, region, "profile/" + id);
        String now = Instant.now().toString();

        Profile profile = new Profile();
        profile.setProfileId(id);
        profile.setProfileArn(arn);
        profile.setName(name);
        profile.setRequireInstanceProperties(requireInstanceProperties);
        profile.setEnabled(enabled);
        profile.setCreatedBy(regionResolver.buildGlobalArn("iam", "root"));
        profile.setSessionPolicy(sessionPolicy);
        profile.setRoleArns(roleArns);
        profile.setManagedPolicyArns(managedPolicyArns);
        profile.setCreatedAt(now);
        profile.setUpdatedAt(now);
        profile.setDurationSeconds(durationSeconds);
        profile.setAcceptRoleSessionName(acceptRoleSessionName);
        profile.setTags(tags);

        profiles.put(key(region, id), profile);
        return profile;
    }

    public Profile getProfile(String profileId, String region) {
        return requireProfile(profileId, region);
    }

    public Profile updateProfile(String profileId, JsonNode request, String region) {
        Profile profile = requireProfile(profileId, region);
        requireObject(request, "Request body");
        if (hasNonNull(request, "name")) {
            profile.setName(validateName(request.get("name").asString()));
        }
        if (request.has("sessionPolicy")) {
            profile.setSessionPolicy(request.get("sessionPolicy").isNull()
                    ? null
                    : request.get("sessionPolicy").asString());
        }
        if (hasNonNull(request, "roleArns")) {
            profile.setRoleArns(parseStringList(request, "roleArns", false, MAX_ROLE_ARNS));
        }
        if (hasNonNull(request, "managedPolicyArns")) {
            profile.setManagedPolicyArns(parseStringList(request, "managedPolicyArns", false, MAX_MANAGED_POLICIES));
        }
        if (hasNonNull(request, "durationSeconds")) {
            profile.setDurationSeconds(validateDuration(request.get("durationSeconds").asInt()));
        }
        if (hasNonNull(request, "acceptRoleSessionName")) {
            profile.setAcceptRoleSessionName(request.get("acceptRoleSessionName").asBoolean());
        }
        profile.setUpdatedAt(Instant.now().toString());
        profiles.put(key(region, profileId), profile);
        return profile;
    }

    public Profile deleteProfile(String profileId, String region) {
        Profile profile = requireProfile(profileId, region);
        profiles.delete(key(region, profileId));
        return profile;
    }

    public Profile enableProfile(String profileId, String region) {
        Profile profile = requireProfile(profileId, region);
        profile.setEnabled(true);
        profile.setUpdatedAt(Instant.now().toString());
        profiles.put(key(region, profileId), profile);
        return profile;
    }

    public Profile disableProfile(String profileId, String region) {
        Profile profile = requireProfile(profileId, region);
        profile.setEnabled(false);
        profile.setUpdatedAt(Instant.now().toString());
        profiles.put(key(region, profileId), profile);
        return profile;
    }

    public Page<Profile> listProfiles(String region, Integer pageSize, String nextToken) {
        List<Profile> all = listByRegion(profiles, region, Comparator.comparing(Profile::getProfileId));
        return paginate(all, pageSize, nextToken);
    }

    public Profile putAttributeMapping(String profileId, JsonNode request, String region) {
        Profile profile = requireProfile(profileId, region);
        requireObject(request, "Request body");
        String certificateField = validateCertificateField(requiredText(request, "certificateField"));
        if (!request.has("mappingRules") || !request.get("mappingRules").isArray()
                || request.get("mappingRules").isEmpty()) {
            throw validation("mappingRules must be a non-empty array");
        }
        List<MappingRule> rules = new ArrayList<>();
        for (JsonNode ruleNode : request.get("mappingRules")) {
            String specifier = requiredText(ruleNode, "specifier");
            rules.add(new MappingRule(specifier));
        }

        List<AttributeMapping> mappings = new ArrayList<>(profile.getAttributeMappings());
        mappings.removeIf(m -> certificateField.equals(m.getCertificateField()));
        mappings.add(new AttributeMapping(certificateField, rules));
        profile.setAttributeMappings(mappings);
        profile.setUpdatedAt(Instant.now().toString());
        profiles.put(key(region, profileId), profile);
        return profile;
    }

    public Profile deleteAttributeMapping(String profileId, String certificateField,
                                          List<String> specifiers, String region) {
        Profile profile = requireProfile(profileId, region);
        String field = validateCertificateField(certificateField);
        List<AttributeMapping> mappings = new ArrayList<>(profile.getAttributeMappings());
        if (specifiers == null || specifiers.isEmpty()) {
            mappings.removeIf(m -> field.equals(m.getCertificateField()));
        } else {
            Set<String> toRemove = new LinkedHashSet<>(specifiers);
            List<AttributeMapping> updated = new ArrayList<>();
            for (AttributeMapping mapping : mappings) {
                if (!field.equals(mapping.getCertificateField())) {
                    updated.add(mapping);
                    continue;
                }
                List<MappingRule> remaining = new ArrayList<>();
                for (MappingRule rule : mapping.getMappingRules()) {
                    if (!toRemove.contains(rule.getSpecifier())) {
                        remaining.add(rule);
                    }
                }
                if (!remaining.isEmpty()) {
                    updated.add(new AttributeMapping(field, remaining));
                }
            }
            mappings = updated;
        }
        profile.setAttributeMappings(mappings);
        profile.setUpdatedAt(Instant.now().toString());
        profiles.put(key(region, profileId), profile);
        return profile;
    }

    // ------------------------------------------------------------------ crls

    public Crl importCrl(JsonNode request, String region) {
        requireObject(request, "Request body");
        String name = validateName(requiredText(request, "name"));
        String crlData = validateBase64(requiredText(request, "crlData"), "crlData");
        String trustAnchorArn = requiredText(request, "trustAnchorArn");
        requireTrustAnchorByArn(trustAnchorArn, region);
        boolean enabled = hasNonNull(request, "enabled") && request.get("enabled").asBoolean();
        Map<String, String> tags = parseAndValidateTags(request.get("tags"));

        String id = UUID.randomUUID().toString();
        String arn = regionResolver.buildArn(SERVICE, region, "crl/" + id);
        String now = Instant.now().toString();

        Crl crl = new Crl();
        crl.setCrlId(id);
        crl.setCrlArn(arn);
        crl.setName(name);
        crl.setEnabled(enabled);
        crl.setCrlData(crlData);
        crl.setTrustAnchorArn(trustAnchorArn);
        crl.setCreatedAt(now);
        crl.setUpdatedAt(now);
        crl.setTags(tags);

        crls.put(key(region, id), crl);
        return crl;
    }

    public Crl getCrl(String crlId, String region) {
        return requireCrl(crlId, region);
    }

    public Crl updateCrl(String crlId, JsonNode request, String region) {
        Crl crl = requireCrl(crlId, region);
        requireObject(request, "Request body");
        if (hasNonNull(request, "name")) {
            crl.setName(validateName(request.get("name").asString()));
        }
        if (hasNonNull(request, "crlData")) {
            crl.setCrlData(validateBase64(request.get("crlData").asString(), "crlData"));
        }
        crl.setUpdatedAt(Instant.now().toString());
        crls.put(key(region, crlId), crl);
        return crl;
    }

    public Crl deleteCrl(String crlId, String region) {
        Crl crl = requireCrl(crlId, region);
        crls.delete(key(region, crlId));
        return crl;
    }

    public Crl enableCrl(String crlId, String region) {
        Crl crl = requireCrl(crlId, region);
        crl.setEnabled(true);
        crl.setUpdatedAt(Instant.now().toString());
        crls.put(key(region, crlId), crl);
        return crl;
    }

    public Crl disableCrl(String crlId, String region) {
        Crl crl = requireCrl(crlId, region);
        crl.setEnabled(false);
        crl.setUpdatedAt(Instant.now().toString());
        crls.put(key(region, crlId), crl);
        return crl;
    }

    public Page<Crl> listCrls(String region, Integer pageSize, String nextToken) {
        List<Crl> all = listByRegion(crls, region, Comparator.comparing(Crl::getCrlId));
        return paginate(all, pageSize, nextToken);
    }

    // -------------------------------------------------------------- subjects

    public Subject getSubject(String subjectId, String region) {
        return subjects.get(key(region, subjectId))
                .orElseThrow(() -> notFound("Subject " + subjectId + " not found."));
    }

    public Page<Subject> listSubjects(String region, Integer pageSize, String nextToken) {
        List<Subject> all = listByRegion(subjects, region, Comparator.comparing(Subject::getSubjectId));
        return paginate(all, pageSize, nextToken);
    }

    // ------------------------------------------------------------------ tags

    public void tagResource(String resourceArn, JsonNode tagsNode) {
        Map<String, String> incoming = parseAndValidateTags(tagsNode);
        TaggedResource target = requireTaggedResource(resourceArn);
        Map<String, String> merged = new LinkedHashMap<>(target.tags());
        merged.putAll(incoming);
        if (merged.size() > MAX_TAGS) {
            throw new AwsException("TooManyTagsException",
                    "Resource cannot have more than " + MAX_TAGS + " tags.", 400);
        }
        target.save(merged);
    }

    public void untagResource(String resourceArn, List<String> tagKeys) {
        TaggedResource target = requireTaggedResource(resourceArn);
        if (tagKeys == null || tagKeys.isEmpty()) {
            return;
        }
        Map<String, String> updated = new LinkedHashMap<>(target.tags());
        for (String tagKey : tagKeys) {
            updated.remove(tagKey);
        }
        target.save(updated);
    }

    public Map<String, String> listTagsForResource(String resourceArn) {
        return new LinkedHashMap<>(requireTaggedResource(resourceArn).tags());
    }

    Map<String, String> storedResourceTags(String region, String account, String arn) {
        if (!AwsArnUtils.isArnFor(arn, SERVICE)) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String resourceType = parsed.resourceType();
        String id = parsed.resourceId();
        if (id == null || id.isBlank()) {
            return Map.of();
        }
        String storageKey = key(region, id);
        if ("trust-anchor".equals(resourceType)) {
            return AccountAwareStorageBackend.readInAccount(trustAnchors, account, storageKey)
                    .map(TrustAnchor::getTags).orElse(Map.of());
        }
        if ("profile".equals(resourceType)) {
            return AccountAwareStorageBackend.readInAccount(profiles, account, storageKey)
                    .map(Profile::getTags).orElse(Map.of());
        }
        if ("crl".equals(resourceType)) {
            return AccountAwareStorageBackend.readInAccount(crls, account, storageKey)
                    .map(Crl::getTags).orElse(Map.of());
        }
        return Map.of();
    }

    @Override
    public void clear() {
        trustAnchors.clear();
        profiles.clear();
        crls.clear();
        subjects.clear();
    }

    // --------------------------------------------------------------- helpers

    private interface TaggedResource {
        Map<String, String> tags();

        void save(Map<String, String> updated);
    }

    private TaggedResource requireTaggedResource(String resourceArn) {
        if (resourceArn == null || resourceArn.isBlank() || !AwsArnUtils.isArnFor(resourceArn, SERVICE)) {
            throw notFound("Resource " + resourceArn + " not found.");
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(resourceArn);
        if (!parsed.accountId().equals(regionResolver.getAccountId())) {
            throw notFound("Resource " + resourceArn + " not found.");
        }
        String region = parsed.region();
        String resourceType = parsed.resourceType();
        String id = parsed.resourceId();
        String storageKey = key(region, id);

        if ("trust-anchor".equals(resourceType)) {
            TrustAnchor anchor = trustAnchors.get(storageKey)
                    .orElseThrow(() -> notFound("TrustAnchor " + resourceArn + " not found."));
            return new TaggedResource() {
                @Override
                public Map<String, String> tags() {
                    return anchor.getTags();
                }

                @Override
                public void save(Map<String, String> updated) {
                    anchor.setTags(updated);
                    trustAnchors.put(storageKey, anchor);
                }
            };
        }
        if ("profile".equals(resourceType)) {
            Profile profile = profiles.get(storageKey)
                    .orElseThrow(() -> notFound("Profile " + resourceArn + " not found."));
            return new TaggedResource() {
                @Override
                public Map<String, String> tags() {
                    return profile.getTags();
                }

                @Override
                public void save(Map<String, String> updated) {
                    profile.setTags(updated);
                    profiles.put(storageKey, profile);
                }
            };
        }
        if ("crl".equals(resourceType)) {
            Crl crl = crls.get(storageKey)
                    .orElseThrow(() -> notFound("CRL " + resourceArn + " not found."));
            return new TaggedResource() {
                @Override
                public Map<String, String> tags() {
                    return crl.getTags();
                }

                @Override
                public void save(Map<String, String> updated) {
                    crl.setTags(updated);
                    crls.put(storageKey, crl);
                }
            };
        }
        throw notFound("Resource " + resourceArn + " not found.");
    }

    private TrustAnchor requireTrustAnchor(String trustAnchorId, String region) {
        return trustAnchors.get(key(region, trustAnchorId))
                .orElseThrow(() -> notFound("TrustAnchor " + trustAnchorId + " not found."));
    }

    private void requireTrustAnchorByArn(String trustAnchorArn, String region) {
        if (!AwsArnUtils.isArnFor(trustAnchorArn, SERVICE, "trust-anchor")) {
            throw notFound("TrustAnchor " + trustAnchorArn + " not found.");
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(trustAnchorArn);
        if (!parsed.accountId().equals(regionResolver.getAccountId())
                || !parsed.region().equals(region)) {
            throw notFound("TrustAnchor " + trustAnchorArn + " not found.");
        }
        requireTrustAnchor(parsed.resourceId(), region);
    }

    private Profile requireProfile(String profileId, String region) {
        return profiles.get(key(region, profileId))
                .orElseThrow(() -> notFound("Profile " + profileId + " not found."));
    }

    private Crl requireCrl(String crlId, String region) {
        return crls.get(key(region, crlId))
                .orElseThrow(() -> notFound("CRL " + crlId + " not found."));
    }

    private List<NotificationSettingDetail> defaultNotificationSettings() {
        String configuredBy = ServicePrincipals.of(SERVICE);
        List<NotificationSettingDetail> defaults = new ArrayList<>();
        defaults.add(new NotificationSettingDetail(
                true, EVENT_CA_EXPIRY, DEFAULT_NOTIFICATION_THRESHOLD, DEFAULT_CHANNEL, configuredBy));
        defaults.add(new NotificationSettingDetail(
                true, EVENT_EE_EXPIRY, DEFAULT_NOTIFICATION_THRESHOLD, DEFAULT_CHANNEL, configuredBy));
        return defaults;
    }

    private void applyNotificationSettings(List<NotificationSettingDetail> target,
                                           JsonNode settingsNode, String configuredBy) {
        if (!settingsNode.isArray()) {
            throw validation("notificationSettings must be an array");
        }
        if (settingsNode.size() > 50) {
            throw validation("notificationSettings cannot contain more than 50 entries");
        }
        for (JsonNode entry : settingsNode) {
            if (!entry.has("enabled") || !entry.get("enabled").isBoolean()) {
                throw validation("notificationSetting.enabled is required");
            }
            boolean enabled = entry.get("enabled").asBoolean();
            String event = validateEvent(requiredText(entry, "event"));
            String channel = hasNonNull(entry, "channel")
                    ? validateChannel(entry.get("channel").asString())
                    : DEFAULT_CHANNEL;
            Integer threshold = null;
            if (hasNonNull(entry, "threshold")) {
                int value = entry.get("threshold").asInt();
                if (value < MIN_THRESHOLD || value > MAX_THRESHOLD) {
                    throw validation("threshold must be between " + MIN_THRESHOLD + " and " + MAX_THRESHOLD);
                }
                threshold = value;
            } else if (enabled) {
                throw validation("threshold is required when notification setting is enabled");
            }
            NotificationSettingDetail detail = new NotificationSettingDetail(
                    enabled, event, threshold, channel, configuredBy);
            int idx = findNotificationSettingIndex(target, event, channel);
            if (idx >= 0) {
                target.set(idx, detail);
            } else {
                target.add(detail);
            }
        }
    }

    private int findNotificationSettingIndex(List<NotificationSettingDetail> list,
                                             String event, String channel) {
        for (int i = 0; i < list.size(); i++) {
            NotificationSettingDetail item = list.get(i);
            if (event.equals(item.getEvent()) && channel.equals(item.getChannel())) {
                return i;
            }
        }
        return -1;
    }

    private Source parseAndValidateSource(JsonNode sourceNode) {
        if (sourceNode == null || !sourceNode.isObject()) {
            throw validation("source is required");
        }
        String sourceType = requiredText(sourceNode, "sourceType");
        if (!TRUST_ANCHOR_TYPES.contains(sourceType)) {
            throw validation("Invalid sourceType: " + sourceType);
        }
        JsonNode dataNode = sourceNode.get("sourceData");
        if (dataNode == null || !dataNode.isObject()) {
            throw validation("source.sourceData is required");
        }
        SourceData data = new SourceData();
        if ("AWS_ACM_PCA".equals(sourceType)) {
            data.setAcmPcaArn(requiredText(dataNode, "acmPcaArn"));
        } else if ("CERTIFICATE_BUNDLE".equals(sourceType)) {
            data.setX509CertificateData(requiredText(dataNode, "x509CertificateData"));
        } else {
            if (hasNonNull(dataNode, "x509CertificateData")) {
                data.setX509CertificateData(dataNode.get("x509CertificateData").asString());
            }
            if (hasNonNull(dataNode, "acmPcaArn")) {
                data.setAcmPcaArn(dataNode.get("acmPcaArn").asString());
            }
        }
        Source source = new Source();
        source.setSourceType(sourceType);
        source.setSourceData(data);
        return source;
    }

    private Map<String, String> parseAndValidateTags(JsonNode tagsNode) {
        Map<String, String> result = new LinkedHashMap<>();
        if (tagsNode == null || tagsNode.isNull()) {
            return result;
        }
        if (!tagsNode.isArray()) {
            throw validation("tags must be an array");
        }
        if (tagsNode.size() > MAX_TAGS) {
            throw new AwsException("TooManyTagsException",
                    "Resource cannot have more than " + MAX_TAGS + " tags.", 400);
        }
        for (JsonNode tag : tagsNode) {
            String tagKey = requiredText(tag, "key");
            String tagValue = tag.has("value") && !tag.get("value").isNull()
                    ? tag.get("value").asString()
                    : "";
            result.put(tagKey, tagValue);
        }
        return result;
    }

    private List<String> parseStringList(JsonNode request, String field, boolean required, int maxSize) {
        if (!request.has(field) || request.get(field).isNull()) {
            if (required) {
                throw validation(field + " is required");
            }
            return new ArrayList<>();
        }
        JsonNode node = request.get(field);
        if (!node.isArray()) {
            throw validation(field + " must be an array");
        }
        if (node.size() > maxSize) {
            throw validation(field + " cannot contain more than " + maxSize + " entries");
        }
        List<String> list = new ArrayList<>();
        for (JsonNode item : node) {
            list.add(item.asString());
        }
        return list;
    }

    private String validateName(String name) {
        if (name.isEmpty() || name.length() > 255 || !RESOURCE_NAME_PATTERN.matcher(name).matches()) {
            throw validation("Invalid name: " + name);
        }
        return name;
    }

    private int validateDuration(int duration) {
        if (duration < MIN_DURATION_SECONDS || duration > MAX_DURATION_SECONDS) {
            throw validation("durationSeconds must be between "
                    + MIN_DURATION_SECONDS + " and " + MAX_DURATION_SECONDS);
        }
        return duration;
    }

    private String validateEvent(String event) {
        if (!NOTIFICATION_EVENTS.contains(event)) {
            throw validation("Invalid notification event: " + event);
        }
        return event;
    }

    private String validateChannel(String channel) {
        if (!NOTIFICATION_CHANNELS.contains(channel)) {
            throw validation("Invalid notification channel: " + channel);
        }
        return channel;
    }

    private String validateCertificateField(String certificateField) {
        if (certificateField == null || !CERTIFICATE_FIELDS.contains(certificateField)) {
            throw validation("Invalid certificateField: " + certificateField);
        }
        return certificateField;
    }

    private String validateBase64(String value, String field) {
        try {
            Base64.getDecoder().decode(value);
            return value;
        } catch (IllegalArgumentException e) {
            throw validation(field + " must be valid base64");
        }
    }

    private <T> List<T> listByRegion(AccountAwareStorageBackend<T> store, String region,
                                     Comparator<T> comparator) {
        String prefix = region + "/";
        List<T> result = new ArrayList<>();
        for (String storageKey : store.keys()) {
            if (storageKey.startsWith(prefix)) {
                store.get(storageKey).ifPresent(result::add);
            }
        }
        result.sort(comparator);
        return result;
    }

    private <T> Page<T> paginate(List<T> all, Integer pageSize, String nextToken) {
        int limit = pageSize == null ? DEFAULT_PAGE_SIZE : pageSize;
        if (limit < 1) {
            throw validation("pageSize must be positive");
        }
        int offset = 0;
        if (nextToken != null && !nextToken.isBlank()) {
            try {
                offset = Integer.parseInt(nextToken);
            } catch (NumberFormatException e) {
                throw validation("Invalid nextToken");
            }
            if (offset < 0 || offset > all.size()) {
                throw validation("Invalid nextToken");
            }
        }
        int end = Math.min(all.size(), offset + limit);
        List<T> items = new ArrayList<>(all.subList(offset, end));
        String outToken = end < all.size() ? Integer.toString(end) : null;
        return new Page<>(items, outToken);
    }

    private static String key(String region, String id) {
        return region + "/" + id;
    }

    private static boolean hasNonNull(JsonNode node, String field) {
        return node.has(field) && !node.get(field).isNull();
    }

    private static void requireObject(JsonNode node, String name) {
        if (node == null || !node.isObject()) {
            throw validation(name + " must be a JSON object");
        }
    }

    private static String requiredText(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull()) {
            throw validation(field + " is required");
        }
        String text = node.get(field).asString();
        if (text.isBlank()) {
            throw validation(field + " is required");
        }
        return text;
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    private static AwsException notFound(String message) {
        return new AwsException("ResourceNotFoundException", message, 404);
    }
}
