package io.floci.aws.services.rolesanywhere;

import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.rolesanywhere.model.AttributeMapping;
import io.floci.aws.services.rolesanywhere.model.CredentialSummary;
import io.floci.aws.services.rolesanywhere.model.Crl;
import io.floci.aws.services.rolesanywhere.model.InstanceProperty;
import io.floci.aws.services.rolesanywhere.model.MappingRule;
import io.floci.aws.services.rolesanywhere.model.NotificationSettingDetail;
import io.floci.aws.services.rolesanywhere.model.Profile;
import io.floci.aws.services.rolesanywhere.model.Source;
import io.floci.aws.services.rolesanywhere.model.SourceData;
import io.floci.aws.services.rolesanywhere.model.Subject;
import io.floci.aws.services.rolesanywhere.model.TipConfiguration;
import io.floci.aws.services.rolesanywhere.model.TrustAnchor;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.regex.Pattern;

import static io.floci.aws.services.rolesanywhere.RolesAnywhereErrors.notFound;
import static io.floci.aws.services.rolesanywhere.RolesAnywhereErrors.validation;

/**
 * IAM Roles Anywhere control plane: trust anchors, profiles, attribute mappings,
 * CRLs, subjects, notification settings, and tags. {@link RolesAnywhereSessionService} reads them to authenticate a
 * {@code CreateSession} request.
 */
@ApplicationScoped
public class RolesAnywhereService implements Resettable, AccountPurgeable {

    static final String SERVICE = "rolesanywhere";

    private static final int MAX_TAGS = 50;
    private static final int MAX_ROLE_ARNS = 250;
    private static final int MAX_MANAGED_POLICIES = 50;
    private static final int DEFAULT_DURATION_SECONDS = 3600;
    private static final int MIN_DURATION_SECONDS = 900;
    private static final int MAX_DURATION_SECONDS = 43200;
    private static final int DEFAULT_NOTIFICATION_THRESHOLD = 45;
    private static final int MIN_THRESHOLD = 1;
    private static final int MAX_THRESHOLD = 360;
    private static final int DEFAULT_PAGE_SIZE = 100;
    private static final int RESOURCE_LOCK_STRIPES = 64;
    private static final int MAX_NEXT_TOKEN_LENGTH = 10000;
    private static final int MAX_ALIAS_NAME_LENGTH = 256;
    private static final String DEFAULT_CHANNEL = "ALL";
    private static final String EVENT_CA_EXPIRY = "CA_CERTIFICATE_EXPIRY";
    private static final String EVENT_EE_EXPIRY = "END_ENTITY_CERTIFICATE_EXPIRY";

    private static final String UUID_REGEX = "[a-f0-9]{8}-([a-z0-9]{4}-){3}[a-z0-9]{12}";
    private static final Pattern UUID_PATTERN = Pattern.compile(UUID_REGEX);
    private static final Pattern RESOURCE_NAME_PATTERN = Pattern.compile("[ a-zA-Z0-9-_]*");
    private static final JsonMapper RESOURCE_COPIER = JsonMapper.builder().build();
    private static final Pattern ALIAS_NAME_PATTERN =
            Pattern.compile("(?!.*//)([A-Za-z]([A-Za-z0-9_/-]*[A-Za-z0-9_-])?)?");
    private static final Set<String> TRUST_ANCHOR_TYPES = Set.of(
            "AWS_ACM_PCA", "CERTIFICATE_BUNDLE", "SELF_SIGNED_REPOSITORY");
    private static final Set<String> NOTIFICATION_EVENTS = Set.of(EVENT_CA_EXPIRY, EVENT_EE_EXPIRY);
    private static final Set<String> NOTIFICATION_CHANNELS = Set.of(DEFAULT_CHANNEL);
    private static final Set<String> CERTIFICATE_FIELDS = Set.of("x509Subject", "x509Issuer", "x509SAN");
    private static final Set<String> TIP_STATUSES = Set.of("ENABLED", "DISABLED");
    private static final Set<String> TIP_SUBJECT_TYPES = Set.of("workload", "user");
    private static final Set<String> TIP_SUBJECT_SOURCES = Set.of("x509Subject/CN", "x509SAN/URI");

    private final AccountAwareStorageBackend<TrustAnchor> trustAnchors;
    private final AccountAwareStorageBackend<Profile> profiles;
    private final AccountAwareStorageBackend<Crl> crls;
    private final AccountAwareStorageBackend<Subject> subjects;
    private final RegionResolver regionResolver;
    private final StripedLocks resourceLocks = new StripedLocks(RESOURCE_LOCK_STRIPES);
    /** The ID of the subject of each X.509 subject seen since the start; the store alone says what exists. */
    final Map<String, String> subjectIds = new ConcurrentHashMap<>();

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
        String aliasName = hasNonNull(request, "aliasName")
                ? validateAliasName(request.get("aliasName").asString())
                : null;
        Boolean crlDpRevocationEnabled = hasNonNull(request, "crlDpRevocationEnabled")
                ? request.get("crlDpRevocationEnabled").asBoolean()
                : null;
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
        anchor.setAliasName(aliasName);
        anchor.setAliasArn(aliasArn(region, "trust-anchor", aliasName));
        anchor.setCrlDpRevocationEnabled(crlDpRevocationEnabled);

        trustAnchors.put(key(region, id), anchor);
        return anchor;
    }

    public TrustAnchor getTrustAnchor(String trustAnchorId, String region) {
        return requireTrustAnchor(trustAnchorId, region);
    }

    public TrustAnchor updateTrustAnchor(String trustAnchorId, JsonNode request, String region) {
        synchronized (resourceLock(region, "trust-anchor", trustAnchorId)) {
            TrustAnchor anchor = requireTrustAnchor(trustAnchorId, region);
            requireObject(request, "Request body");
            String newName = hasNonNull(request, "name") ? validateName(request.get("name").asString()) : null;
            Source newSource = hasNonNull(request, "source") ? parseAndValidateSource(request.get("source")) : null;
            boolean hasAliasName = hasNonNull(request, "aliasName");
            String newAliasName = hasAliasName ? validateAliasName(request.get("aliasName").asString()) : null;
            String previousAliasName = null;
            Boolean newCrlDpRevocationEnabled = hasNonNull(request, "crlDpRevocationEnabled")
                    ? request.get("crlDpRevocationEnabled").asBoolean()
                    : null;

            if (newName != null) {
                anchor.setName(newName);
            }
            if (hasAliasName) {
                previousAliasName = previousAlias(anchor.getAliasName(), newAliasName);
                anchor.setAliasName(newAliasName);
                anchor.setAliasArn(aliasArn(region, "trust-anchor", newAliasName));
            }
            if (newCrlDpRevocationEnabled != null) {
                anchor.setCrlDpRevocationEnabled(newCrlDpRevocationEnabled);
            }
            if (newSource != null) {
                anchor.setSource(newSource);
            }
            anchor.setUpdatedAt(Instant.now().toString());
            trustAnchors.put(key(region, trustAnchorId), anchor);
            return withPreviousAlias(anchor, TrustAnchor.class, previousAliasName, TrustAnchor::setPreviousAliasName);
        }
    }

    public TrustAnchor deleteTrustAnchor(String trustAnchorId, String region) {
        synchronized (resourceLock(region, "trust-anchor", trustAnchorId)) {
            TrustAnchor anchor = requireTrustAnchor(trustAnchorId, region);
            trustAnchors.delete(key(region, trustAnchorId));
            return anchor;
        }
    }

    public TrustAnchor enableTrustAnchor(String trustAnchorId, String region) {
        synchronized (resourceLock(region, "trust-anchor", trustAnchorId)) {
            TrustAnchor anchor = requireTrustAnchor(trustAnchorId, region);
            anchor.setEnabled(true);
            anchor.setUpdatedAt(Instant.now().toString());
            trustAnchors.put(key(region, trustAnchorId), anchor);
            return anchor;
        }
    }

    public TrustAnchor disableTrustAnchor(String trustAnchorId, String region) {
        synchronized (resourceLock(region, "trust-anchor", trustAnchorId)) {
            TrustAnchor anchor = requireTrustAnchor(trustAnchorId, region);
            anchor.setEnabled(false);
            anchor.setUpdatedAt(Instant.now().toString());
            trustAnchors.put(key(region, trustAnchorId), anchor);
            return anchor;
        }
    }

    public Page<TrustAnchor> listTrustAnchors(String region, Integer pageSize, String nextToken) {
        List<TrustAnchor> all = listByRegion(trustAnchors, region,
                Comparator.comparing(TrustAnchor::getTrustAnchorId));
        return paginate(all, TrustAnchor::getTrustAnchorId, pageSize, nextToken);
    }

    public TrustAnchor putNotificationSettings(JsonNode request, String region) {
        requireObject(request, "Request body");
        String trustAnchorId = requiredText(request, "trustAnchorId");
        synchronized (resourceLock(region, "trust-anchor", trustAnchorId)) {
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
    }

    public TrustAnchor resetNotificationSettings(JsonNode request, String region) {
        requireObject(request, "Request body");
        String trustAnchorId = requiredText(request, "trustAnchorId");
        synchronized (resourceLock(region, "trust-anchor", trustAnchorId)) {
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
                upsertNotificationSetting(settings, new NotificationSettingDetail(
                        true, event, DEFAULT_NOTIFICATION_THRESHOLD, channel, defaultConfiguredBy));
            }
            anchor.setNotificationSettings(settings);
            anchor.setUpdatedAt(Instant.now().toString());
            trustAnchors.put(key(region, trustAnchorId), anchor);
            return anchor;
        }
    }

    // -------------------------------------------------------------- profiles

    public Profile createProfile(JsonNode request, String region) {
        requireObject(request, "Request body");
        String name = validateName(requiredText(request, "name"));
        List<String> roleArns = parseArnList(request, "roleArns", true, MAX_ROLE_ARNS, "role");
        List<String> managedPolicyArns = parseArnList(
                request, "managedPolicyArns", false, MAX_MANAGED_POLICIES, "policy");
        int durationSeconds = hasNonNull(request, "durationSeconds")
                ? validateDuration(request.get("durationSeconds").asInt())
                : DEFAULT_DURATION_SECONDS;
        boolean enabled = hasNonNull(request, "enabled") && request.get("enabled").asBoolean();
        boolean requireInstanceProperties = hasNonNull(request, "requireInstanceProperties")
                && request.get("requireInstanceProperties").asBoolean();
        boolean acceptRoleSessionName = hasNonNull(request, "acceptRoleSessionName")
                && request.get("acceptRoleSessionName").asBoolean();
        String sessionPolicy = hasNonNull(request, "sessionPolicy") ? request.get("sessionPolicy").asString() : null;
        String aliasName = hasNonNull(request, "aliasName")
                ? validateAliasName(request.get("aliasName").asString())
                : null;
        String aliasArn = aliasArn(region, "profile", aliasName);
        TipConfiguration tipConfiguration = hasNonNull(request, "tipConfiguration")
                ? parseAndValidateTipConfiguration(request.get("tipConfiguration"))
                : null;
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
        profile.setAliasName(aliasName);
        profile.setAliasArn(aliasArn);
        profile.setTipConfiguration(tipConfiguration);
        profile.setTags(tags);
        profile.setAttributeMappings(defaultAttributeMappings());

        profiles.put(key(region, id), profile);
        return profile;
    }

    /**
     * The mapping rules a profile starts with, as the generated {@code roleSessions} gives them from the user guide:
     * "The following attributes are mapped by default when you create a profile".
     */
    private static List<AttributeMapping> defaultAttributeMappings() {
        List<AttributeMapping> mappings = new ArrayList<>();
        IamAuthorizedActions.roleSession(ServicePrincipals.of(SERVICE)).ifPresent(session -> {
            for (IamAuthorizedActions.AttributeMapping mapping : session.attributeMappings()) {
                List<MappingRule> rules = new ArrayList<>();
                mapping.specifiers().forEach(specifier -> rules.add(new MappingRule(specifier)));
                mappings.add(new AttributeMapping(mapping.certificateField(), rules));
            }
        });
        return mappings;
    }

    public Profile getProfile(String profileId, String region) {
        return requireProfile(profileId, region);
    }

    public Profile updateProfile(String profileId, JsonNode request, String region) {
        synchronized (resourceLock(region, "profile", profileId)) {
            Profile profile = requireProfile(profileId, region);
            requireObject(request, "Request body");
            // Validate all fields before mutating the stored profile so a failed update leaves state unchanged.
            String newName = hasNonNull(request, "name") ? validateName(request.get("name").asString()) : null;
            boolean hasSessionPolicy = request.has("sessionPolicy");
            String newSessionPolicy = hasSessionPolicy && !request.get("sessionPolicy").isNull()
                    ? request.get("sessionPolicy").asString()
                    : null;
            List<String> newRoleArns = hasNonNull(request, "roleArns")
                    ? parseArnList(request, "roleArns", false, MAX_ROLE_ARNS, "role")
                    : null;
            List<String> newManagedPolicyArns = hasNonNull(request, "managedPolicyArns")
                    ? parseArnList(request, "managedPolicyArns", false, MAX_MANAGED_POLICIES, "policy")
                    : null;
            Integer newDuration = hasNonNull(request, "durationSeconds")
                    ? validateDuration(request.get("durationSeconds").asInt())
                    : null;
            Boolean newAcceptRoleSessionName = hasNonNull(request, "acceptRoleSessionName")
                    ? request.get("acceptRoleSessionName").asBoolean()
                    : null;
            boolean hasAliasName = hasNonNull(request, "aliasName");
            String newAliasName = hasAliasName ? validateAliasName(request.get("aliasName").asString()) : null;
            String previousAliasName = null;
            TipConfiguration newTipConfig = hasNonNull(request, "tipConfiguration")
                    ? parseAndValidateTipConfiguration(request.get("tipConfiguration"))
                    : null;

            if (newName != null) {
                profile.setName(newName);
            }
            if (hasSessionPolicy) {
                profile.setSessionPolicy(newSessionPolicy);
            }
            if (newRoleArns != null) {
                profile.setRoleArns(newRoleArns);
            }
            if (newManagedPolicyArns != null) {
                profile.setManagedPolicyArns(newManagedPolicyArns);
            }
            if (newDuration != null) {
                profile.setDurationSeconds(newDuration);
            }
            if (newAcceptRoleSessionName != null) {
                profile.setAcceptRoleSessionName(newAcceptRoleSessionName);
            }
            if (hasAliasName) {
                previousAliasName = previousAlias(profile.getAliasName(), newAliasName);
                profile.setAliasName(newAliasName);
                profile.setAliasArn(aliasArn(region, "profile", newAliasName));
            }
            if (newTipConfig != null) {
                profile.setTipConfiguration(newTipConfig);
            }
            profile.setUpdatedAt(Instant.now().toString());
            profiles.put(key(region, profileId), profile);
            return withPreviousAlias(profile, Profile.class, previousAliasName, Profile::setPreviousAliasName);
        }
    }

    public Profile deleteProfile(String profileId, String region) {
        synchronized (resourceLock(region, "profile", profileId)) {
            Profile profile = requireProfile(profileId, region);
            profiles.delete(key(region, profileId));
            return profile;
        }
    }

    public Profile enableProfile(String profileId, String region) {
        synchronized (resourceLock(region, "profile", profileId)) {
            Profile profile = requireProfile(profileId, region);
            profile.setEnabled(true);
            profile.setUpdatedAt(Instant.now().toString());
            profiles.put(key(region, profileId), profile);
            return profile;
        }
    }

    public Profile disableProfile(String profileId, String region) {
        synchronized (resourceLock(region, "profile", profileId)) {
            Profile profile = requireProfile(profileId, region);
            profile.setEnabled(false);
            profile.setUpdatedAt(Instant.now().toString());
            profiles.put(key(region, profileId), profile);
            return profile;
        }
    }

    public Page<Profile> listProfiles(String region, Integer pageSize, String nextToken) {
        List<Profile> all = listByRegion(profiles, region, Comparator.comparing(Profile::getProfileId));
        return paginate(all, Profile::getProfileId, pageSize, nextToken);
    }

    public Profile putAttributeMapping(String profileId, JsonNode request, String region) {
        synchronized (resourceLock(region, "profile", profileId)) {
            Profile profile = requireProfile(profileId, region);
            requireObject(request, "Request body");
            String certificateField = validateCertificateField(requiredText(request, "certificateField"));
            if (!request.has("mappingRules") || !request.get("mappingRules").isArray()
                    || request.get("mappingRules").isEmpty()) {
                throw validation("mappingRules must be a non-empty array");
            }
            List<MappingRule> rules = new ArrayList<>();
            for (JsonNode ruleNode : request.get("mappingRules")) {
                String specifier = mappingSpecifier(certificateField, requiredText(ruleNode, "specifier"));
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
    }

    public Profile deleteAttributeMapping(String profileId, String certificateField,
                                          List<String> specifiers, String region) {
        synchronized (resourceLock(region, "profile", profileId)) {
            Profile profile = requireProfile(profileId, region);
            String field = validateCertificateField(certificateField);
            List<AttributeMapping> mappings = new ArrayList<>(profile.getAttributeMappings());
            if (specifiers == null || specifiers.isEmpty()) {
                mappings.removeIf(m -> field.equals(m.getCertificateField()));
            } else {
                Set<String> toRemove = new LinkedHashSet<>();
                for (String specifier : specifiers) {
                    toRemove.add(normalizedSpecifier(field, specifier));
                }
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
        String aliasName = hasNonNull(request, "aliasName")
                ? validateAliasName(request.get("aliasName").asString())
                : null;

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
        crl.setAliasName(aliasName);
        crl.setAliasArn(aliasArn(region, "crl", aliasName));

        crls.put(key(region, id), crl);
        return crl;
    }

    public Crl getCrl(String crlId, String region) {
        return requireCrl(crlId, region);
    }

    public Crl updateCrl(String crlId, JsonNode request, String region) {
        synchronized (resourceLock(region, "crl", crlId)) {
            Crl crl = requireCrl(crlId, region);
            requireObject(request, "Request body");
            String newName = hasNonNull(request, "name") ? validateName(request.get("name").asString()) : null;
            String newCrlData = hasNonNull(request, "crlData")
                    ? validateBase64(request.get("crlData").asString(), "crlData")
                    : null;
            boolean hasAliasName = hasNonNull(request, "aliasName");
            String newAliasName = hasAliasName ? validateAliasName(request.get("aliasName").asString()) : null;
            String previousAliasName = null;

            if (newName != null) {
                crl.setName(newName);
            }
            if (hasAliasName) {
                previousAliasName = previousAlias(crl.getAliasName(), newAliasName);
                crl.setAliasName(newAliasName);
                crl.setAliasArn(aliasArn(region, "crl", newAliasName));
            }
            if (newCrlData != null) {
                crl.setCrlData(newCrlData);
            }
            crl.setUpdatedAt(Instant.now().toString());
            crls.put(key(region, crlId), crl);
            return withPreviousAlias(crl, Crl.class, previousAliasName, Crl::setPreviousAliasName);
        }
    }

    public Crl deleteCrl(String crlId, String region) {
        synchronized (resourceLock(region, "crl", crlId)) {
            Crl crl = requireCrl(crlId, region);
            crls.delete(key(region, crlId));
            return crl;
        }
    }

    public Crl enableCrl(String crlId, String region) {
        synchronized (resourceLock(region, "crl", crlId)) {
            Crl crl = requireCrl(crlId, region);
            crl.setEnabled(true);
            crl.setUpdatedAt(Instant.now().toString());
            crls.put(key(region, crlId), crl);
            return crl;
        }
    }

    public Crl disableCrl(String crlId, String region) {
        synchronized (resourceLock(region, "crl", crlId)) {
            Crl crl = requireCrl(crlId, region);
            crl.setEnabled(false);
            crl.setUpdatedAt(Instant.now().toString());
            crls.put(key(region, crlId), crl);
            return crl;
        }
    }

    public Page<Crl> listCrls(String region, Integer pageSize, String nextToken) {
        List<Crl> all = listByRegion(crls, region, Comparator.comparing(Crl::getCrlId));
        return paginate(all, Crl::getCrlId, pageSize, nextToken);
    }

    // -------------------------------------------------------------- subjects

    public Subject getSubject(String subjectId, String region) {
        return subjects.get(key(region, subjectId))
                .orElseThrow(() -> notFound("Subject " + subjectId + " not found."));
    }

    public Page<Subject> listSubjects(String region, Integer pageSize, String nextToken) {
        List<Subject> all = listByRegion(subjects, region, Comparator.comparing(Subject::getSubjectId));
        return paginate(all, Subject::getSubjectId, pageSize, nextToken);
    }

    /**
     * Records that {@code certificate} authenticated a request, on the one subject of its X.509 subject, created the
     * first time it is seen. A subject holds each certificate once, with the last request it made.
     *
     * @param failed whether the authenticated request was refused its session
     */
    Subject recordAuthentication(X509Certificate certificate, Map<String, String> instanceProperties, boolean failed,
                                 String region) {
        String name = certificate.getSubjectX500Principal().getName();
        String now = Instant.now().toString();
        synchronized (resourceLock(region, "subject", name)) {
            Subject subject = findSubject(name, region).orElseGet(() -> newSubject(name, now, region));
            CredentialSummary credential = credentialSummary(certificate, failed, now);
            List<CredentialSummary> credentials = new ArrayList<>(subject.getCredentials());
            credentials.removeIf(known -> credential.getSerialNumber().equals(known.getSerialNumber())
                    && credential.getIssuer().equals(known.getIssuer()));
            credentials.addFirst(credential);
            subject.setCredentials(credentials);
            if (!instanceProperties.isEmpty()) {
                InstanceProperty property = new InstanceProperty();
                property.setSeenAt(now);
                property.setProperties(instanceProperties);
                property.setFailed(failed);
                subject.setInstanceProperties(List.of(property));
            }
            subject.setLastSeenAt(now);
            subject.setUpdatedAt(now);
            subjects.put(key(region, subject.getSubjectId()), subject);
            subjectIds.put(subjectIdKey(name, region), subject.getSubjectId());
            return subject;
        }
    }

    /** Reads every subject only for a name not seen since the start. */
    private Optional<Subject> findSubject(String x509Subject, String region) {
        return Optional.ofNullable(subjectIds.get(subjectIdKey(x509Subject, region)))
                .flatMap(id -> subjects.get(key(region, id)))
                .or(() -> listByRegion(subjects, region, Comparator.comparing(Subject::getSubjectId)).stream()
                        .filter(known -> x509Subject.equals(known.getX509Subject()))
                        .findFirst());
    }

    private String subjectIdKey(String x509Subject, String region) {
        return regionResolver.getAccountId() + ":" + region + ":" + x509Subject;
    }

    private Subject newSubject(String x509Subject, String now, String region) {
        String id = UUID.randomUUID().toString();
        Subject subject = new Subject();
        subject.setSubjectId(id);
        subject.setSubjectArn(regionResolver.buildArn(SERVICE, region, "subject/" + id));
        subject.setEnabled(true);
        subject.setX509Subject(x509Subject);
        subject.setCreatedAt(now);
        return subject;
    }

    private static CredentialSummary credentialSummary(X509Certificate certificate, boolean failed, String now) {
        CredentialSummary credential = new CredentialSummary();
        credential.setSeenAt(now);
        credential.setSerialNumber(certificate.getSerialNumber().toString());
        credential.setIssuer(certificate.getIssuerX500Principal().getName());
        credential.setEnabled(true);
        credential.setX509CertificateData(pem(certificate));
        credential.setFailed(failed);
        return credential;
    }

    private static String pem(X509Certificate certificate) {
        try {
            return Pem.encode(certificate);
        } catch (CertificateEncodingException e) {
            throw new IllegalStateException("A certificate that was read cannot be written", e);
        }
    }

    /** The trust anchor that {@code arn}, its own ARN or its alias's, names in the calling account and Region. */
    Optional<TrustAnchor> findTrustAnchor(String arn, String region) {
        return listByRegion(trustAnchors, region, Comparator.comparing(TrustAnchor::getTrustAnchorId)).stream()
                .filter(anchor -> arn.equals(anchor.getTrustAnchorArn()) || arn.equals(anchor.getAliasArn()))
                .findFirst();
    }

    /** The profile that {@code arn}, its own ARN or its alias's, names in the calling account and Region. */
    Optional<Profile> findProfile(String arn, String region) {
        return listByRegion(profiles, region, Comparator.comparing(Profile::getProfileId)).stream()
                .filter(profile -> arn.equals(profile.getProfileArn()) || arn.equals(profile.getAliasArn()))
                .findFirst();
    }

    /** The enabled certificate revocation lists of a trust anchor. */
    List<Crl> enabledCrls(String trustAnchorArn, String region) {
        return listByRegion(crls, region, Comparator.comparing(Crl::getCrlId)).stream()
                .filter(crl -> crl.isEnabled() && trustAnchorArn.equals(crl.getTrustAnchorArn()))
                .toList();
    }

    // ------------------------------------------------------------------ tags

    public void tagResource(String resourceArn, JsonNode tagsNode) {
        Map<String, String> incoming = parseAndValidateTags(tagsNode);
        AwsArnUtils.Arn parsed = requireServiceArn(resourceArn);
        synchronized (resourceLock(parsed.region(), parsed.resourceType(), parsed.resourceId())) {
            TaggedResource target = requireTaggedResource(resourceArn, parsed);
            Map<String, String> merged = new LinkedHashMap<>(target.tags());
            merged.putAll(incoming);
            if (merged.size() > MAX_TAGS) {
                throw tooManyTags();
            }
            target.save(merged);
        }
    }

    public void untagResource(String resourceArn, List<String> tagKeys) {
        AwsArnUtils.Arn parsed = requireServiceArn(resourceArn);
        synchronized (resourceLock(parsed.region(), parsed.resourceType(), parsed.resourceId())) {
            TaggedResource target = requireTaggedResource(resourceArn, parsed);
            if (tagKeys == null || tagKeys.isEmpty()) {
                return;
            }
            Map<String, String> updated = new LinkedHashMap<>(target.tags());
            for (String tagKey : tagKeys) {
                updated.remove(tagKey);
            }
            target.save(updated);
        }
    }

    public Map<String, String> listTagsForResource(String resourceArn) {
        return new LinkedHashMap<>(requireTaggedResource(resourceArn).tags());
    }

    Map<String, String> storedResourceTags(String region, String account, String arn) {
        return findTaggedResource(arn, account, region, true)
                .map(TaggedResource::tags)
                .orElse(Map.of());
    }

    @Override
    public void clear() {
        trustAnchors.clear();
        profiles.clear();
        crls.clear();
        subjects.clear();
        subjectIds.clear();
    }

    @Override
    public void purgeAccount(String accountId) {
        subjectIds.keySet().removeIf(subject -> subject.startsWith(accountId + ":"));
    }

    // --------------------------------------------------------------- helpers

    private interface TaggedResource {
        Map<String, String> tags();

        void save(Map<String, String> updated);
    }

    private AwsArnUtils.Arn requireServiceArn(String resourceArn) {
        if (resourceArn == null || resourceArn.isBlank() || !AwsArnUtils.isArnFor(resourceArn, SERVICE)) {
            throw notFound("Resource " + resourceArn + " not found.");
        }
        return AwsArnUtils.parse(resourceArn);
    }

    private TaggedResource requireTaggedResource(String resourceArn) {
        return requireTaggedResource(resourceArn, requireServiceArn(resourceArn));
    }

    private TaggedResource requireTaggedResource(String resourceArn, AwsArnUtils.Arn parsed) {
        return findTaggedResource(resourceArn, regionResolver.getAccountId(), parsed.region(), false)
                .orElseThrow(() -> notFound("Resource " + resourceArn + " not found."));
    }

    private Optional<TaggedResource> findTaggedResource(String arn, String account, String region,
                                                        boolean crossAccountRead) {
        if (arn == null || !AwsArnUtils.isArnFor(arn, SERVICE)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.accountId().equals(account)
                || !parsed.region().equals(region)
                || !matchesRegionPartition(parsed)) {
            return Optional.empty();
        }
        String resourceType = parsed.resourceType();
        String id = parsed.resourceId();
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        String storageKey = key(region, id);

        if ("trust-anchor".equals(resourceType)) {
            Optional<TrustAnchor> found = crossAccountRead
                    ? AccountAwareStorageBackend.readInAccount(trustAnchors, account, storageKey)
                    : trustAnchors.get(storageKey);
            return found.filter(anchor -> arn.equals(anchor.getTrustAnchorArn()))
                    .map(anchor -> new TaggedResource() {
                        @Override
                        public Map<String, String> tags() {
                            return anchor.getTags();
                        }

                        @Override
                        public void save(Map<String, String> updated) {
                            anchor.setTags(updated);
                            trustAnchors.put(storageKey, anchor);
                        }
                    });
        }
        if ("profile".equals(resourceType)) {
            Optional<Profile> found = crossAccountRead
                    ? AccountAwareStorageBackend.readInAccount(profiles, account, storageKey)
                    : profiles.get(storageKey);
            return found.filter(profile -> arn.equals(profile.getProfileArn()))
                    .map(profile -> new TaggedResource() {
                        @Override
                        public Map<String, String> tags() {
                            return profile.getTags();
                        }

                        @Override
                        public void save(Map<String, String> updated) {
                            profile.setTags(updated);
                            profiles.put(storageKey, profile);
                        }
                    });
        }
        if ("crl".equals(resourceType)) {
            Optional<Crl> found = crossAccountRead
                    ? AccountAwareStorageBackend.readInAccount(crls, account, storageKey)
                    : crls.get(storageKey);
            return found.filter(crl -> arn.equals(crl.getCrlArn()))
                    .map(crl -> new TaggedResource() {
                        @Override
                        public Map<String, String> tags() {
                            return crl.getTags();
                        }

                        @Override
                        public void save(Map<String, String> updated) {
                            crl.setTags(updated);
                            crls.put(storageKey, crl);
                        }
                    });
        }
        return Optional.empty();
    }

    private boolean matchesRegionPartition(AwsArnUtils.Arn parsed) {
        if (parsed.region().isBlank()) {
            return false;
        }
        return regionResolver.inRegionPartition(parsed);
    }

    private Object resourceLock(String region, String resourceType, String resourceId) {
        return resourceLocks.lockFor(
                regionResolver.getAccountId() + ":" + region + ":" + resourceType + ":" + resourceId);
    }

    private TrustAnchor requireTrustAnchor(String trustAnchorId, String region) {
        if (trustAnchorId == null || !UUID_PATTERN.matcher(trustAnchorId).matches()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.pattern("trustAnchorId", trustAnchorId, UUID_REGEX));
        }
        return trustAnchors.get(key(region, trustAnchorId))
                .orElseThrow(() -> notFound("TrustAnchor not found"));
    }

    private void requireTrustAnchorByArn(String trustAnchorArn, String region) {
        if (!AwsArnUtils.isArnFor(trustAnchorArn, SERVICE, "trust-anchor")) {
            throw notFound("TrustAnchor not found");
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(trustAnchorArn);
        if (!parsed.accountId().equals(regionResolver.getAccountId())
                || !parsed.region().equals(region)
                || !matchesRegionPartition(parsed)) {
            throw notFound("TrustAnchor not found");
        }
        TrustAnchor anchor = trustAnchors.get(key(region, parsed.resourceId()))
                .orElseThrow(() -> notFound("TrustAnchor not found"));
        if (!trustAnchorArn.equals(anchor.getTrustAnchorArn())) {
            throw notFound("TrustAnchor not found");
        }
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
                String violation = SmithyValidationErrors.outOfRange(
                        "notificationSettings.threshold", value, MIN_THRESHOLD, MAX_THRESHOLD);
                if (violation != null) {
                    throw SmithyValidationErrors.validationException(violation);
                }
                threshold = value;
            } else if (enabled) {
                throw validation("threshold is required when notification setting is enabled");
            }
            upsertNotificationSetting(target, new NotificationSettingDetail(
                    enabled, event, threshold, channel, configuredBy));
        }
    }

    private void upsertNotificationSetting(List<NotificationSettingDetail> target,
                                           NotificationSettingDetail detail) {
        for (int i = 0; i < target.size(); i++) {
            NotificationSettingDetail item = target.get(i);
            if (detail.getEvent().equals(item.getEvent())
                    && detail.getChannel().equals(item.getChannel())) {
                target.set(i, detail);
                return;
            }
        }
        target.add(detail);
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
            String certData = requiredText(dataNode, "x509CertificateData");
            validateX509CertificateBundle(certData);
            data.setX509CertificateData(certData);
        } else {
            if (hasNonNull(dataNode, "x509CertificateData")) {
                String certData = dataNode.get("x509CertificateData").asString();
                if (!certData.isBlank()) {
                    validateX509CertificateBundle(certData);
                }
                data.setX509CertificateData(certData);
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

    private TipConfiguration parseAndValidateTipConfiguration(JsonNode tipNode) {
        if (!tipNode.isObject()) {
            throw validation("tipConfiguration must be a JSON object");
        }
        String status = requiredText(tipNode, "status");
        if (!TIP_STATUSES.contains(status)) {
            throw validation("Invalid tipConfiguration.status: " + status);
        }
        String subjectType = null;
        if (hasNonNull(tipNode, "subjectType")) {
            subjectType = tipNode.get("subjectType").asString();
            if (!TIP_SUBJECT_TYPES.contains(subjectType)) {
                throw validation("Invalid tipConfiguration.subjectType: " + subjectType);
            }
        }
        String subjectSource = null;
        if (hasNonNull(tipNode, "subjectSource")) {
            subjectSource = tipNode.get("subjectSource").asString();
            if (!TIP_SUBJECT_SOURCES.contains(subjectSource)) {
                throw validation("Invalid tipConfiguration.subjectSource: " + subjectSource);
            }
        }
        return new TipConfiguration(status, subjectType, subjectSource);
    }

    private Map<String, String> parseAndValidateTags(JsonNode tagsNode) {
        Map<String, String> result = new LinkedHashMap<>();
        if (tagsNode == null || tagsNode.isNull()) {
            return result;
        }
        if (!tagsNode.isArray()) {
            throw validation("tags must be an array");
        }
        for (JsonNode tag : tagsNode) {
            String tagKey = requiredText(tag, "key");
            String tagValue = tag.has("value") && !tag.get("value").isNull()
                    ? tag.get("value").asString()
                    : "";
            result.put(tagKey, tagValue);
        }
        if (result.size() > MAX_TAGS) {
            throw tooManyTags();
        }
        return result;
    }

    private List<String> parseArnList(JsonNode request, String field, boolean required,
                                      int maxSize, String expectedResourceType) {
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
        List<String> quoted = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            quoted.add(item == null || item.isNull() ? "null" : item.asString());
        }
        String sizeViolation = SmithyValidationErrors.Violations.QUOTED.sizeOutOfRange(
                field, "[" + String.join(", ", quoted) + "]", node.size(), 0, maxSize);
        if (sizeViolation != null) {
            throw SmithyValidationErrors.validationException(sizeViolation);
        }
        List<String> list = new ArrayList<>();
        for (JsonNode item : node) {
            if (item == null || item.isNull()) {
                throw validation(field + " entries must be valid IAM " + expectedResourceType + " ARNs");
            }
            String arn = item.asString();
            if (arn.isBlank() || !AwsArnUtils.isArnFor(arn, "iam", expectedResourceType)) {
                throw validation("Invalid IAM " + expectedResourceType + " ARN in " + field + ": " + arn);
            }
            list.add(arn);
        }
        return list;
    }

    private String validateName(String name) {
        if (name.isBlank() || name.length() > 255 || !RESOURCE_NAME_PATTERN.matcher(name).matches()) {
            throw validation("Invalid name: " + name);
        }
        return name;
    }

    private String aliasArn(String region, String resourceType, String aliasName) {
        return aliasName == null || aliasName.isEmpty()
                ? null
                : regionResolver.buildArn(SERVICE, region, "alias/" + resourceType + "/" + aliasName);
    }

    /** The alias a resource had before this change, or null when an update leaves the alias as it was. */
    private static String previousAlias(String current, String updated) {
        return current != null && !current.equals(updated) ? current : null;
    }

    private <T> T withPreviousAlias(T stored, Class<T> type, String previousAliasName, BiConsumer<T, String> setter) {
        if (previousAliasName == null) {
            return stored;
        }
        T response = RESOURCE_COPIER.convertValue(stored, type);
        setter.accept(response, previousAliasName);
        return response;
    }

    private String validateAliasName(String aliasName) {
        if (aliasName.length() > MAX_ALIAS_NAME_LENGTH || !ALIAS_NAME_PATTERN.matcher(aliasName).matches()) {
            throw validation("Invalid aliasName: " + aliasName);
        }
        return aliasName.isEmpty() ? null : aliasName;
    }

    private int validateDuration(int duration) {
        String violation = durationViolation(duration);
        if (violation != null) {
            throw SmithyValidationErrors.validationException(violation);
        }
        return duration;
    }

    /** What is wrong with {@code duration} as the seconds of a profile or a session; null for nothing. */
    static String durationViolation(int duration) {
        return SmithyValidationErrors.outOfRange(
                "durationSeconds", duration, MIN_DURATION_SECONDS, MAX_DURATION_SECONDS);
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

    /**
     * The specifier as a profile reports it. A SAN {@code Name} and {@code Name/} both mean every name, which
     * is reported as {@code Name/*}.
     */
    private static String normalizedSpecifier(String certificateField, String specifier) {
        if ("x509SAN".equals(certificateField) && ("Name".equals(specifier) || "Name/".equals(specifier))) {
            return "Name/*";
        }
        return specifier;
    }

    private String mappingSpecifier(String certificateField, String specifier) {
        if ("x509SAN".equals(certificateField) && !isValidSanSpecifier(specifier)) {
            throw validation("Unable to validate specifier (" + specifier
                    + ") on the target (SUBJECT_ALTERNATIVE_NAME)");
        }
        return normalizedSpecifier(certificateField, specifier);
    }

    private static boolean isValidSanSpecifier(String specifier) {
        return "DNS".equals(specifier) || "URI".equals(specifier) || "Name".equals(specifier)
                || specifier.startsWith("Name/");
    }

    private void validateX509CertificateBundle(String certData) {
        if (certData == null || !certData.contains("-----BEGIN CERTIFICATE-----")) {
            throw validation("Error creating TrustAnchor. Bad certificate data");
        }
        try {
            Collection<? extends Certificate> certs = CertificateFactory.getInstance("X.509")
                    .generateCertificates(new ByteArrayInputStream(certData.getBytes(StandardCharsets.UTF_8)));
            if (certs == null || certs.isEmpty()) {
                throw validation("Error creating TrustAnchor. Bad certificate data");
            }
        } catch (CertificateException e) {
            throw validation("Error creating TrustAnchor. Bad certificate data");
        }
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

    private <T> Page<T> paginate(List<T> all, Function<T, String> keyExtractor,
                                 Integer pageSize, String nextToken) {
        int limit = pageSize == null ? DEFAULT_PAGE_SIZE : pageSize;
        if (limit < 1) {
            throw validation("pageSize must be positive");
        }
        int start = 0;
        if (nextToken != null) {
            if (nextToken.isBlank() || nextToken.length() > MAX_NEXT_TOKEN_LENGTH) {
                throw validation("Invalid nextToken");
            }
            start = all.size();
            for (int i = 0; i < all.size(); i++) {
                if (keyExtractor.apply(all.get(i)).compareTo(nextToken) > 0) {
                    start = i;
                    break;
                }
            }
        }
        int count = Math.min(limit, all.size() - start);
        int end = start + count;
        List<T> items = new ArrayList<>(all.subList(start, end));
        String outToken = end < all.size() ? keyExtractor.apply(all.get(end - 1)) : null;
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

    private static AwsException tooManyTags() {
        return validation("The resultant tag set must not have more than 50 user tags.");
    }
}
