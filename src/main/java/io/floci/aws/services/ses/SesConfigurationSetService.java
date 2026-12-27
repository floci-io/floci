package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.ses.model.ArchivingOptions;
import io.floci.aws.services.ses.model.CloudWatchDimensionConfiguration;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.ContactListOptions;
import io.floci.aws.services.ses.model.DeliveryOptions;
import io.floci.aws.services.ses.model.EventBridgeDestination;
import io.floci.aws.services.ses.model.EventDestination;
import io.floci.aws.services.ses.model.MessageSecurityOptions;
import io.floci.aws.services.ses.model.MessageThreading;
import io.floci.aws.services.ses.model.SuppressionOptions;
import io.floci.aws.services.ses.model.Tag;
import io.floci.aws.services.ses.model.TrackingOptions;
import io.floci.aws.services.ses.model.VdmOptions;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Configuration sets, extracted from {@link SesService} as the next step of the store-based domain
 * split: the store, key derivation, name validation, CRUD, the domain-pure option setters, and the
 * event destinations live here.
 *
 * <p>The option validation that reads OTHER domains lives here too, with the cross-domain probes
 * (a verified domain identity for tracking, an existing dedicated IP pool for delivery) injected
 * as predicates by the facade, so the service owns every validated create and option operation
 * without gaining a peer-service dependency. The ARN-dispatched configuration-set tagging and the
 * send-time validation ({@link #validateForSending}: existence plus the sending-paused gate) live
 * here as well; the facade keeps the send-path reads (event publishing, effective suppression
 * reasons) and the tenant delete-guard around {@link #remove}.
 */
@ApplicationScoped
public class SesConfigurationSetService implements SesTaggable {

    private static final Logger LOG = Logger.getLogger(SesConfigurationSetService.class);

    private static final Set<String> VDM_FEATURE_STATES = Set.of("ENABLED", "DISABLED");

    private static final String INVALID_SNS_DESTINATION = "InvalidSNSDestination";
    private static final String INVALID_FIREHOSE_DESTINATION = "InvalidFirehoseDestination";
    private static final String EVENT_BUS_RESOURCE_PREFIX = "event-bus/";
    private static final String DEFAULT_EVENT_BUS_RESOURCE = EVENT_BUS_RESOURCE_PREFIX + "default";
    private static final Pattern SNS_TOPIC_NAME = Pattern.compile("[A-Za-z0-9_-]{1,256}(\\.fifo)?");
    // The pattern SES declares for the stored value, quoted in the violation it answers on v2.
    private static final Pattern STORED_SNS_TOPIC_ARN = Pattern.compile(
            "arn:aws[^:]*:sns:[a-zA-Z0-9\\-]*:\\d{12}:[a-zA-Z_0-9+=,.@\\-_/:]+"); // partition-literal: AWS's fixed wording
    private static final List<String> VALID_EVENT_TYPES = List.of(
            "SEND", "REJECT", "BOUNCE", "COMPLAINT", "DELIVERY", "OPEN", "CLICK",
            "RENDERING_FAILURE", "DELIVERY_DELAY", "SUBSCRIPTION");

    private final StorageBackend<String, ConfigurationSet> configSetStore;

    private final SesEventPublisher eventPublisher;

    private final RegionResolver regionResolver;

    /** Held from reading the tracking options to storing them, as each write keeps part of the stored ones. */
    private final Object trackingOptionsLock = new Object();

    @Inject
    public SesConfigurationSetService(StorageFactory storageFactory, SesEventPublisher eventPublisher,
                                      RegionResolver regionResolver) {
        this(storageFactory.create("ses", "ses-config-sets.json",
                new TypeReference<Map<String, ConfigurationSet>>() {}), eventPublisher, regionResolver);
    }

    SesConfigurationSetService(StorageBackend<String, ConfigurationSet> configSetStore,
                               SesEventPublisher eventPublisher, RegionResolver regionResolver) {
        this.configSetStore = configSetStore;
        this.eventPublisher = eventPublisher;
        this.regionResolver = regionResolver;
    }

    /**
     * v1 CreateConfigurationSet / v2 CreateConfigurationSet: the full probe-confirmed validation
     * sequence (name, suppression reasons, tracking, delivery, VDM, message threading, a duplicate
     * name, the contact list, then the tags) followed by the write. The cross-domain checks arrive
     * from the facade.
     */
    public ConfigurationSet createConfigurationSet(ConfigurationSet configSet, String region,
                                                   Predicate<String> verifiedDomainIdentity,
                                                   Predicate<String> dedicatedIpPoolExists,
                                                   Consumer<ContactListOptions> contactListCheck) {
        if (configSet == null) {
            throw new AwsException("InvalidParameterValue",
                    "ConfigurationSetName is required.", 400);
        }
        validateName(configSet.getName());
        if (configSet.getSuppressionOptions() != null
                && configSet.getSuppressionOptions().getSuppressedReasons() != null) {
            for (String reason : configSet.getSuppressionOptions().getSuppressedReasons()) {
                if (reason == null) {
                    throw new AwsException("BadRequestException",
                            invalidSuppressionReasonMessage(null), 400);
                }
                if (!isValidSuppressionReason(reason)) {
                    throw SmithyValidationErrors.badRequest(
                            "Value at "
                                    + "'suppressionOptions.suppressedReasons' failed to satisfy "
                                    + "constraint: Member must satisfy constraint: "
                                    + "[Member must satisfy enum value set: [BOUNCE, COMPLAINT]]");
                }
            }
        }
        validateTrackingOptions(configSet.getTrackingOptions(), verifiedDomainIdentity);
        validateDeliveryOptions(configSet.getDeliveryOptions(), dedicatedIpPoolExists);
        validateVdmOptions(configSet.getVdmOptions());
        if (configSet.getTrackingOptions() != null && configSet.getTrackingOptions().getMessageThreading() != null) {
            MessageThreading threading = configSet.getTrackingOptions().getMessageThreading();
            SesMessageThreadingRules.requireStatus(threading);
            SesMessageThreadingRules.requireRuleSetWhenEnabled(threading);
            SesMessageThreadingRules.requireLocalRuleSet(threading, regionResolver.partitionForRegion(region), region,
                    regionResolver.getAccountId());
        }
        requireAbsent(configSet.getName(), region);
        if (configSet.getContactListOptions() != null) {
            contactListCheck.accept(configSet.getContactListOptions());
        }
        SesTags.validate(configSet.getTags());
        return create(configSet, region);
    }

    /** The raw duplicate check, timestamp, and write behind the validated create above. */
    public ConfigurationSet create(ConfigurationSet configSet, String region) {
        String key = configSetKey(region, configSet.getName());
        requireAbsent(configSet.getName(), region);
        if (configSet.getCreatedTimestamp() == null) {
            configSet.setCreatedTimestamp(Instant.now());
        }
        configSetStore.put(key, configSet);
        LOG.infov("Created SES configuration set: {0} in region {1}", configSet.getName(), region);
        return configSet;
    }

    private void requireAbsent(String name, String region) {
        if (configSetStore.get(configSetKey(region, name)).isPresent()) {
            throw new AwsException("ConfigurationSetAlreadyExists",
                    "Configuration set " + name + " already exists.", 400);
        }
    }

    public ConfigurationSet get(String name, String region) {
        return configSetStore.get(configSetKey(region, name))
                .orElseThrow(() -> new AwsException("ConfigurationSetDoesNotExist",
                        "Configuration set <" + name + "> does not exist.", 400));
    }

    public PaginatedResult<ConfigurationSet> list(String region, SesListPaging paging, Integer pageSize,
                                                  String nextToken) {
        return paging.page(region, list(region), ConfigurationSet::getName, pageSize, nextToken);
    }

    /** By name, as SES lists them; the paged lists resume on the same order. */
    public List<ConfigurationSet> list(String region) {
        String prefix = "configSet::" + region + "::";
        return configSetStore.scan(k -> k.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(ConfigurationSet::getName))
                .toList();
    }

    /**
     * ListConfigurationSets with a name filter, probed 2026-10-03: SES checks the page size, the
     * name, then the token. The name is not trimmed and is found anywhere in a set's name without
     * regard to case, and a token is bound to it. A null name lists every set.
     */
    public PaginatedResult<ConfigurationSet> listV2(String region, String nameContains, Integer pageSize,
                                                    String nextToken) {
        SesListPaging paging = SesListPaging.V2_LIST_CONFIGURATION_SETS;
        if (nameContains == null) {
            return list(region, paging, pageSize, nextToken);
        }
        // Validated here as well as in page() so the size error wins over the name's length.
        paging.checkRequest(pageSize, nextToken);
        int length = nameContains.codePointCount(0, nameContains.length());
        if (length < 3 || length > 64) {
            throw new AwsException("BadRequestException",
                    "CONFIGURATION_SET_NAME_CONTAINS must be between 3 and 64 characters", 400);
        }
        String name = nameContains.toLowerCase(Locale.ROOT);
        List<ConfigurationSet> matching = list(region).stream()
                .filter(cs -> cs.getName().toLowerCase(Locale.ROOT).contains(name))
                .toList();
        return paging.page(region, name, matching, ConfigurationSet::getName, pageSize, nextToken);
    }

    /** The raw removal; existence and the tenant delete-guard are the facade's orchestration. */
    public void remove(String name, String region) {
        configSetStore.delete(configSetKey(region, name));
        LOG.infov("Deleted SES configuration set: {0} in region {1}", name, region);
    }

    /**
     * Validate that a non-blank {@code ConfigurationSetName} is usable for a send. Performs
     * two gates:
     *   1. Existence: raises {@code ConfigurationSetDoesNotExist} (400) when the set is
     *      missing in the given region. The V2 REST controller's {@code remapV1Exception}
     *      translates that into {@code NotFoundException 404}; V1 Query keeps the original.
     *   2. Sending-enabled: raises {@code ConfigurationSetSendingPausedException} (400)
     *      when the set's {@code SendingEnabled} flag has been turned off via
     *      {@code UpdateConfigurationSetSendingEnabled} (v1) /
     *      {@code PutConfigurationSetSendingOptions} (v2). The V2 controller narrows that
     *      code to {@code SendingPausedException}; V1 keeps the longer form, matching the
     *      exact wire shape AWS returns on each surface.
     * Mirrors AWS SES behaviour: invalid or paused set fails fast instead of silently
     * storing/relaying the message and skipping event publishing later.
     */
    public void validateForSending(String configurationSetName, String region) {
        requireExistsForSending(configurationSetName, region);
        requireSendingNotPaused(configurationSetName, region);
    }

    /**
     * The existence gate of {@link #validateForSending} alone, for a send that pauses later. Only an absent or empty
     * name names no set; one of whitespace alone is looked up like any other, as the send names it.
     */
    public void requireExistsForSending(String configurationSetName, String region) {
        if (configurationSetName == null || configurationSetName.isEmpty()) {
            return;
        }
        get(configurationSetName, region);
    }

    /** The sending-paused gate of {@link #validateForSending} alone, reading a name as the existence gate does. */
    public void requireSendingNotPaused(String configurationSetName, String region) {
        if (configurationSetName == null || configurationSetName.isEmpty()) {
            return;
        }
        ConfigurationSet cs = get(configurationSetName, region);
        if (cs.getSendingEnabled() != null && !cs.getSendingEnabled()) {
            throw new AwsException("ConfigurationSetSendingPausedException",
                    "Sending is paused for configuration set " + configurationSetName, 400);
        }
    }

    // The cross-domain probes (a verified domain identity for tracking, an existing dedicated IP
    // pool for delivery) are injected as predicates by the facade, so this service stays free of
    // peer-service dependencies while owning the full probe-confirmed validation sequences.
    private static final Set<String> HTTPS_POLICIES =
            Set.of("REQUIRE", "REQUIRE_OPEN_ONLY", "OPTIONAL");
    private static final Set<String> TLS_POLICIES = Set.of("REQUIRE", "OPTIONAL");
    private static final List<String> SHARED_POOL_DELIVERY_MODES = List.of("GLOBAL", "REGIONAL", "ACCOUNT");


    void validateTrackingOptions(TrackingOptions options, Predicate<String> verifiedDomainIdentity) {
        Objects.requireNonNull(verifiedDomainIdentity, "verifiedDomainIdentity probe is required");
        if (options == null) {
            return;
        }
        String domain = options.getCustomRedirectDomain();
        String httpsPolicy = options.getHttpsPolicy();
        boolean domainGiven = options.hasRedirectDomain();
        // AWS validation order (verified against real AWS 2026-06-17): the options
        // need a non-blank CustomRedirectDomain, unless they hold MessageThreading
        // (2026-12-25); then the domain must be a verified domain identity (checked
        // even without HttpsPolicy); then HttpsPolicy must be a valid enum.
        if (!domainGiven && options.getMessageThreading() == null) {
            throw new AwsException("BadRequestException",
                    "CustomRedirectDomain must be specified.", 400);
        }
        if (domainGiven && !verifiedDomainIdentity.test(domain)) {
            throw new AwsException("BadRequestException",
                    "Domain <" + domain + "> is not verified under this account.", 400);
        }
        if (httpsPolicy != null && !HTTPS_POLICIES.contains(httpsPolicy)) {
            throw SmithyValidationErrors.badRequest(
                    "Value at 'httpsPolicy' failed to satisfy constraint: "
                            + "Member must satisfy enum value set: [OPTIONAL, REQUIRE, REQUIRE_OPEN_ONLY]");
        }
    }

    void validateDeliveryOptions(DeliveryOptions options, Predicate<String> dedicatedIpPoolExists) {
        Objects.requireNonNull(dedicatedIpPoolExists, "dedicatedIpPoolExists probe is required");
        if (options == null) {
            return;
        }
        if (options.getTlsPolicy() != null && !TLS_POLICIES.contains(options.getTlsPolicy())) {
            throw SmithyValidationErrors.badRequest(
                    "Value at 'tlsPolicy' failed to satisfy constraint: "
                            + "Member must satisfy enum value set: [OPTIONAL, REQUIRE]");
        }
        // The value order follows the model; AWS's own order for this enum is unprobed.
        if (options.getSharedPoolDeliveryMode() != null
                && !SHARED_POOL_DELIVERY_MODES.contains(options.getSharedPoolDeliveryMode())) {
            throw SmithyValidationErrors.badRequest(
                    "Value at 'sharedPoolDeliveryMode' failed to satisfy constraint: "
                            + "Member must satisfy enum value set: " + SHARED_POOL_DELIVERY_MODES);
        }
        // AWS rejects a blank SendingPoolName outright, and a non-existent
        // dedicated IP pool (both verified against real AWS 2026-06-17). The
        // pool must have been created via CreateDedicatedIpPool.
        if (options.getSendingPoolName() != null) {
            if (options.getSendingPoolName().isBlank()) {
                throw new AwsException("BadRequestException",
                        "sendingPoolName can't be blank.", 400);
            }
            if (!dedicatedIpPoolExists.test(options.getSendingPoolName())) {
                throw new AwsException("BadRequestException",
                        "SendingPool <" + options.getSendingPoolName() + "> doesn't exist", 400);
            }
        }
        // AWS constrains MaxDeliverySeconds to [300, 50400] (max verified against
        // real AWS 2026-06-17; min follows the same smithy range-constraint shape).
        if (options.getMaxDeliverySeconds() != null) {
            long maxDeliverySeconds = options.getMaxDeliverySeconds();
            if (maxDeliverySeconds < 300) {
                throw SmithyValidationErrors.badRequest(
                        "Value at 'maxDeliverySeconds' failed to satisfy constraint: "
                                + "Member must have value greater than or equal to 300");
            }
            if (maxDeliverySeconds > 50400) {
                throw SmithyValidationErrors.badRequest(
                        "Value at 'maxDeliverySeconds' failed to satisfy constraint: "
                                + "Member must have value less than or equal to 50400");
            }
        }
    }

    void requireVerifiedRedirectDomain(String domain, Predicate<String> verifiedDomainIdentity) {
        Objects.requireNonNull(verifiedDomainIdentity, "verifiedDomainIdentity probe is required");
        if (domain == null) {
            throw SmithyValidationErrors.validationError(
                    SmithyValidationErrors.notNullWithoutValue("trackingOptions"));
        }
        if (domain.isBlank()) {
            throw new AwsException("InvalidTrackingOptions",
                    "At least one field of TrackingOptions must contain a value.", 400);
        }
        if (!verifiedDomainIdentity.test(domain)) {
            throw new AwsException("InvalidTrackingOptions",
                    "Domain <" + domain + "> is not verified under this account.", 400);
        }
    }

    /**
     * v2 PutConfigurationSetTrackingOptions: validated replace of the redirect domain and HTTPS
     * policy. The operation has no MessageThreading member and leaves the stored one alone.
     */
    public void setTrackingOptions(String configSetName, TrackingOptions options, String region,
                                   Predicate<String> verifiedDomainIdentity) {
        get(configSetName, region);
        validateTrackingOptions(options, verifiedDomainIdentity);
        replaceTrackingOptions(configSetName, options, region);
        LOG.infov("Updated TrackingOptions on configuration set {0} in region {1}", configSetName, region);
    }

    /** The unvalidated replace behind the PUT, which a CloudFormation rollback uses to put prior options back. */
    public void replaceTrackingOptions(String configSetName, TrackingOptions options, String region) {
        synchronized (trackingOptionsLock) {
            ConfigurationSet cs = get(configSetName, region);
            cs.setTrackingOptions(keepMessageThreading(options, cs.getTrackingOptions()));
            save(cs, region);
        }
    }

    private static TrackingOptions keepMessageThreading(TrackingOptions options, TrackingOptions stored) {
        if (stored == null || stored.getMessageThreading() == null) {
            return options;
        }
        TrackingOptions merged = options != null ? options : new TrackingOptions();
        merged.setMessageThreading(stored.getMessageThreading());
        return merged;
    }

    /**
     * v1 and v2 PutConfigurationSetDeliveryOptions: validated replace of the delivery options,
     * except that an omitted SharedPoolDeliveryMode keeps the stored one, as the v2 model documents.
     * v1 has no such member, so a v1 write never clears it.
     */
    public void setDeliveryOptions(String configSetName, DeliveryOptions options, String region,
                                   Predicate<String> dedicatedIpPoolExists) {
        ConfigurationSet cs = get(configSetName, region);
        validateDeliveryOptions(options, dedicatedIpPoolExists);
        cs.setDeliveryOptions(keepSharedPoolDeliveryMode(options, cs.getDeliveryOptions()));
        save(cs, region);
        LOG.infov("Updated DeliveryOptions on configuration set {0} in region {1}", configSetName, region);
    }

    private static DeliveryOptions keepSharedPoolDeliveryMode(DeliveryOptions options, DeliveryOptions stored) {
        if (stored == null || stored.getSharedPoolDeliveryMode() == null
                || (options != null && options.getSharedPoolDeliveryMode() != null)) {
            return options;
        }
        DeliveryOptions merged = options != null ? options : new DeliveryOptions();
        merged.setSharedPoolDeliveryMode(stored.getSharedPoolDeliveryMode());
        return merged;
    }

    /** v1 CreateConfigurationSetTrackingOptions: rejects a set that already has a redirect domain. */
    public void createTrackingOptions(String configSetName, String customRedirectDomain, String region,
                                      Predicate<String> verifiedDomainIdentity) {
        requireVerifiedRedirectDomain(customRedirectDomain, verifiedDomainIdentity);
        synchronized (trackingOptionsLock) {
            ConfigurationSet cs = get(configSetName, region);
            if (cs.getTrackingOptions() != null && cs.getTrackingOptions().hasRedirectDomain()) {
                throw new AwsException("TrackingOptionsAlreadyExistsException",
                        "Configuration set <" + configSetName + "> already has tracking options.", 400);
            }
            TrackingOptions options = new TrackingOptions();
            options.setCustomRedirectDomain(customRedirectDomain);
            if (cs.getTrackingOptions() != null) {
                options.setHttpsPolicy(cs.getTrackingOptions().getHttpsPolicy());
            }
            cs.setTrackingOptions(keepMessageThreading(options, cs.getTrackingOptions()));
            save(cs, region);
        }
        LOG.infov("Created TrackingOptions on configuration set {0} in region {1}", configSetName, region);
    }

    /** v1 UpdateConfigurationSetTrackingOptions: requires existing tracking options. */
    public void updateTrackingOptions(String configSetName, String customRedirectDomain, String region,
                                      Predicate<String> verifiedDomainIdentity) {
        requireVerifiedRedirectDomain(customRedirectDomain, verifiedDomainIdentity);
        synchronized (trackingOptionsLock) {
            ConfigurationSet cs = get(configSetName, region);
            if (cs.getTrackingOptions() == null || !cs.getTrackingOptions().hasRedirectDomain()) {
                throw new AwsException("TrackingOptionsDoesNotExistException",
                        "There are no tracking options for configuration set <" + configSetName + ">", 400);
            }
            cs.getTrackingOptions().setCustomRedirectDomain(customRedirectDomain);
            save(cs, region);
        }
        LOG.infov("Updated TrackingOptions on configuration set {0} in region {1}", configSetName, region);
    }

    @Override
    public List<Tag> storedTags(String name, String region, String accountId) {
        return AccountAwareStorageBackend.readInAccount(configSetStore, accountId, configSetKey(region, name))
                .map(ConfigurationSet::getTags)
                .<List<Tag>>map(ArrayList::new)
                .orElse(List.of());
    }

    /** The ARN-dispatched tag operations, sharing the store behind {@code CreateConfigurationSet.Tags}. */
    @Override
    public List<Tag> listTags(String name, String region) {
        return new ArrayList<>(requireForTags(name, region).getTags());
    }

    @Override
    public void tag(String name, String region, List<Tag> newTags) {
        ConfigurationSet cs = requireForTags(name, region);
        cs.setTags(SesTags.merge(cs.getTags(), newTags));
        configSetStore.put(configSetKey(region, name), cs);
        LOG.infov("Tagged SES configuration set: {0} (region {1}, +{2} tags)", name, region, newTags.size());
    }

    @Override
    public void untag(String name, String region, List<String> tagKeys) {
        ConfigurationSet cs = requireForTags(name, region);
        Set<String> toRemove = new HashSet<>(tagKeys);
        // Copy-on-write: the stored list may be immutable, and unlocked readers iterate it.
        List<Tag> remaining = new ArrayList<>(cs.getTags());
        remaining.removeIf(t -> toRemove.contains(t.key()));
        cs.setTags(remaining);
        configSetStore.put(configSetKey(region, name), cs);
        LOG.infov("Untagged SES configuration set: {0} (region {1}, -{2} keys)", name, region, tagKeys.size());
    }

    private ConfigurationSet requireForTags(String name, String region) {
        return configSetStore.get(configSetKey(region, name))
                .orElseThrow(() -> new AwsException("NotFoundException",
                        "No ConfigurationSet present with name: " + name, 404));
    }

    /** Reads without throwing on absence (the name is still validated, as the key derivation always
     * has), for the facade's send-path lookups. */
    public Optional<ConfigurationSet> find(String name, String region) {
        return configSetStore.get(configSetKey(region, name));
    }

    /** Persists a configuration set mutated by an orchestration that holds the loaded record. */
    public void save(ConfigurationSet configSet, String region) {
        configSetStore.put(configSetKey(region, configSet.getName()), configSet);
    }

    /** For guards that must not trip the key derivation's name validation (the tenant gate). */
    static boolean isValidName(String name) {
        return name != null && SesNames.isValid(name);
    }

    // ──────────────────────── Domain-pure option setters ────────────────────────

    public void setSendingEnabled(String configSetName, boolean enabled, String region) {
        ConfigurationSet cs = get(configSetName, region);
        cs.setSendingEnabled(enabled);
        configSetStore.put(configSetKey(region, configSetName), cs);
        LOG.infov("Updated SendingEnabled on configuration set {0} in region {1}: {2}",
                configSetName, region, enabled);
    }

    public void setReputationMetricsEnabled(String configSetName, boolean metricsEnabled, String region) {
        ConfigurationSet cs = get(configSetName, region);
        cs.setReputationMetricsEnabled(metricsEnabled);
        configSetStore.put(configSetKey(region, configSetName), cs);
        LOG.infov("Updated ReputationMetricsEnabled on configuration set {0} in region {1}: {2}",
                configSetName, region, metricsEnabled);
    }

    public void deleteTrackingOptions(String configSetName, String region) {
        synchronized (trackingOptionsLock) {
            ConfigurationSet cs = get(configSetName, region);
            if (cs.getTrackingOptions() == null || !cs.getTrackingOptions().hasRedirectDomain()) {
                throw new AwsException("TrackingOptionsDoesNotExistException",
                        "There are no tracking options for configuration set <" + configSetName + ">", 400);
            }
            cs.setTrackingOptions(keepMessageThreading(null, cs.getTrackingOptions()));
            configSetStore.put(configSetKey(region, configSetName), cs);
        }
        LOG.infov("Deleted TrackingOptions on configuration set {0} in region {1}", configSetName, region);
    }

    public void setArchivingOptions(String configSetName, ArchivingOptions options, String region) {
        ConfigurationSet cs = get(configSetName, region);
        cs.setArchivingOptions(options);
        configSetStore.put(configSetKey(region, configSetName), cs);
        LOG.infov("Updated ArchivingOptions on configuration set {0} in region {1}", configSetName, region);
    }

    /**
     * UpdateConfigurationSet: a partial update, so null options keep the stored value while the set
     * must still exist. Nothing is stored when any part is refused. SES checks the tracking options
     * a request holds before the set, and a rule set the request does not name is not checked again.
     */
    public void update(String configSetName, MessageSecurityOptions messageSecurityOptions,
                       ContactListOptions contactListOptions, TrackingOptions trackingOptions, String region,
                       Predicate<String> verifiedDomainIdentity, Consumer<ContactListOptions> contactListCheck) {
        if (trackingOptions != null) {
            if (trackingOptions.getMessageThreading() == null && !trackingOptions.hasRedirectDomain()) {
                throw new AwsException("BadRequestException",
                        "Either CustomRedirectDomain or MessageThreading must be specified.", 400);
            }
            validateTrackingOptions(trackingOptions, verifiedDomainIdentity);
            if (trackingOptions.getMessageThreading() != null) {
                SesMessageThreadingRules.requireLocalRuleSet(trackingOptions.getMessageThreading(),
                        regionResolver.partitionForRegion(region), region, regionResolver.getAccountId());
            }
        }
        synchronized (trackingOptionsLock) {
            ConfigurationSet cs = get(configSetName, region);
            if (messageSecurityOptions == null && contactListOptions == null && trackingOptions == null) {
                return;
            }
            TrackingOptions mergedTracking = mergeTrackingOptions(cs.getTrackingOptions(), trackingOptions);
            if (trackingOptions != null && mergedTracking.getMessageThreading() != null) {
                SesMessageThreadingRules.requireRuleSetWhenEnabled(mergedTracking.getMessageThreading());
            }
            if (contactListOptions != null) {
                contactListCheck.accept(contactListOptions);
                cs.setContactListOptions(contactListOptions);
            }
            if (messageSecurityOptions != null) {
                cs.setMessageSecurityOptions(messageSecurityOptions);
            }
            cs.setTrackingOptions(mergedTracking);
            configSetStore.put(configSetKey(region, configSetName), cs);
        }
        LOG.infov("Updated configuration set {0} in region {1}", configSetName, region);
    }

    /** A new object, so a request refused later leaves the stored one as it was. */
    private static TrackingOptions mergeTrackingOptions(TrackingOptions stored, TrackingOptions change) {
        if (change == null) {
            return stored;
        }
        if (stored == null) {
            return change;
        }
        TrackingOptions merged = new TrackingOptions();
        merged.setCustomRedirectDomain(change.getCustomRedirectDomain() != null
                ? change.getCustomRedirectDomain() : stored.getCustomRedirectDomain());
        merged.setHttpsPolicy(change.getHttpsPolicy() != null ? change.getHttpsPolicy() : stored.getHttpsPolicy());
        merged.setMessageThreading(stored.getMessageThreading());
        if (change.getMessageThreading() != null) {
            merged.setMessageThreading(stored.getMessageThreading() == null ? change.getMessageThreading()
                    : stored.getMessageThreading().mergedWith(change.getMessageThreading()));
        }
        return merged;
    }

    public void setVdmOptions(String configSetName, VdmOptions options, String region) {
        ConfigurationSet cs = get(configSetName, region);
        validateVdmOptions(options);
        cs.setVdmOptions(options);
        configSetStore.put(configSetKey(region, configSetName), cs);
        LOG.infov("Updated VdmOptions on configuration set {0} in region {1}", configSetName, region);
    }

    private static void validateVdmOptions(VdmOptions options) {
        if (options == null) {
            return;
        }
        // Enum values verified against real AWS 2026-06-19; messages use the
        // nested member path and the [ENABLED, DISABLED] value set.
        if (options.getDashboardOptions() != null
                && options.getDashboardOptions().getEngagementMetrics() != null
                && !VDM_FEATURE_STATES.contains(options.getDashboardOptions().getEngagementMetrics())) {
            throw SmithyValidationErrors.badRequest(
                    "Value at 'vdmOptions.dashboardOptions.engagementMetrics' "
                            + "failed to satisfy constraint: Member must satisfy enum value set: [ENABLED, DISABLED]");
        }
        if (options.getGuardianOptions() != null
                && options.getGuardianOptions().getOptimizedSharedDelivery() != null
                && !VDM_FEATURE_STATES.contains(options.getGuardianOptions().getOptimizedSharedDelivery())) {
            throw SmithyValidationErrors.badRequest(
                    "Value at 'vdmOptions.guardianOptions.optimizedSharedDelivery' "
                            + "failed to satisfy constraint: Member must satisfy enum value set: [ENABLED, DISABLED]");
        }
    }

    /**
     * Stores per-configuration-set suppression overrides. Mirrors the AWS V2
     * {@code PutConfigurationSetSuppressionOptions} contract: {@code reasons} may
     * be {@code null} or empty (explicit "no filtering" for this set) or a subset
     * of {@code [BOUNCE, COMPLAINT]}. Once set, the value is returned through
     * {@link #get}; downstream callers resolve the effective reasons for a given
     * send via the facade's {@code getEffectiveSuppressedReasons}.
     */
    public void putSuppressionOptions(String configSetName, List<String> reasons, String region) {
        List<String> sanitized = new ArrayList<>();
        if (reasons != null) {
            for (String r : reasons) {
                validateSuppressionReason(r);
                sanitized.add(r);
            }
        }
        ConfigurationSet cs = get(configSetName, region);
        SuppressionOptions options = new SuppressionOptions();
        options.setSuppressedReasons(sanitized);
        cs.setSuppressionOptions(options);
        configSetStore.put(configSetKey(region, configSetName), cs);
        LOG.infov("Updated SuppressionOptions on configuration set {0} in region {1}: {2}",
                configSetName, region, sanitized);
    }

    /**
     * Validation message used by PutConfigurationSetSuppressionOptions. AWS
     * V2 SES uses a different, simpler natural-language sentence on this
     * endpoint than on the three older suppression APIs:
     *   "Reason <X> is invalid, must be one of [BOUNCE, COMPLAINT]."
     * (Verified against real AWS V2 SES on 2026-06-03.) CreateConfigurationSet
     * reports the constraint-style validation message for invalid non-null
     * values but falls back to this sentence for null elements, matching AWS
     * (verified 2026-06-13); see the facade's {@code createConfigurationSet}.
     */
    private static void validateSuppressionReason(String reason) {
        if (!isValidSuppressionReason(reason)) {
            throw new AwsException("BadRequestException",
                    invalidSuppressionReasonMessage(reason), 400);
        }
    }

    private static boolean isValidSuppressionReason(String reason) {
        return "BOUNCE".equals(reason) || "COMPLAINT".equals(reason);
    }

    private static String invalidSuppressionReasonMessage(String reason) {
        return "Reason " + reason + " is invalid, must be one of [BOUNCE, COMPLAINT].";
    }

    // ──────────────────────────── Event destinations ────────────────────────────

    /**
     * @param v2 whether the call came through the v2 API. Probed: v2 create checks the SNS topic
     *           before it looks up the configuration set, while v1 create and both updates
     *           look up the set and the destination name first.
     */
    public void createEventDestination(String configSetName, String eventDestinationName,
                                       EventDestination dest, String accountId, String region, boolean v2) {
        validateEventDestinationName(eventDestinationName);
        validateEventDestination(dest, accountId, region);
        if (v2) {
            validateTargets(dest, configSetName, accountId, region, true);
        }
        ConfigurationSet cs = get(configSetName, region);
        if (indexOfEventDestination(cs.getEventDestinations(), eventDestinationName) >= 0) {
            throw new AwsException("AlreadyExists",
                    "An event destination with name <" + eventDestinationName
                            + "> already exists for configuration set <" + configSetName + ">.", 400);
        }
        if (!v2) {
            validateTargets(dest, configSetName, accountId, region, false);
        }
        dest.setName(eventDestinationName);
        cs.getEventDestinations().add(dest);
        configSetStore.put(configSetKey(region, configSetName), cs);
        LOG.infov("Created SES event destination {0} on configuration set {1} in region {2}",
                eventDestinationName, configSetName, region);
    }

    public List<EventDestination> getEventDestinations(String configSetName, String region) {
        return List.copyOf(get(configSetName, region).getEventDestinations());
    }

    public void updateEventDestination(String configSetName, String eventDestinationName,
                                       EventDestination dest, String accountId, String region, boolean v2) {
        validateEventDestinationName(eventDestinationName);
        validateEventDestination(dest, accountId, region);
        ConfigurationSet cs = get(configSetName, region);
        int index = indexOfEventDestination(cs.getEventDestinations(), eventDestinationName);
        if (index < 0) {
            throw new AwsException("NotFoundException",
                    "An event destination with name <" + eventDestinationName
                            + "> does not exist for configuration set <" + configSetName + ">.", 404);
        }
        validateTargets(dest, configSetName, accountId, region, v2);
        dest.setName(eventDestinationName);
        cs.getEventDestinations().set(index, dest);
        configSetStore.put(configSetKey(region, configSetName), cs);
        LOG.infov("Updated SES event destination {0} on configuration set {1} in region {2}",
                eventDestinationName, configSetName, region);
    }

    public void deleteEventDestination(String configSetName, String eventDestinationName, String region) {
        validateEventDestinationName(eventDestinationName);
        ConfigurationSet cs = get(configSetName, region);
        boolean removed = cs.getEventDestinations().removeIf(ed -> eventDestinationName.equals(ed.getName()));
        if (!removed) {
            throw new AwsException("NotFoundException",
                    "An event destination with name <" + eventDestinationName
                            + "> does not exist for configuration set <" + configSetName + ">.", 404);
        }
        configSetStore.put(configSetKey(region, configSetName), cs);
        LOG.infov("Deleted SES event destination {0} on configuration set {1} in region {2}",
                eventDestinationName, configSetName, region);
    }

    private static int indexOfEventDestination(List<EventDestination> destinations, String name) {
        for (int i = 0; i < destinations.size(); i++) {
            if (name != null && name.equals(destinations.get(i).getName())) {
                return i;
            }
        }
        return -1;
    }

    static void validateEventDestinationName(String name) {
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidParameterValue", "EventDestinationName is required.", 400);
        }
        SesNames.requireAllowedCharacters(name, "InvalidParameterValue", "Invalid event destination name");
        SesNames.requireMaxLength(name, "InvalidParameterValue", "Event destination name");
    }

    static void validateEventDestination(EventDestination dest, String accountId, String region) {
        if (dest == null) {
            throw new AwsException("InvalidParameterValue", "EventDestination is required.", 400);
        }
        List<String> types = dest.getMatchingEventTypes();
        if (types == null || types.isEmpty()) {
            throw new AwsException("InvalidParameterValue", "At least one event type must be specified.", 400);
        }
        for (String t : types) {
            if (t == null || !VALID_EVENT_TYPES.contains(t)) {
                throw new AwsException("InvalidParameterValue",
                        "Invalid event type: " + t + ". Valid values are " + VALID_EVENT_TYPES + ".", 400);
            }
        }
        int destinationCount = countDestinations(dest);
        if (destinationCount == 0) {
            throw new AwsException("InvalidParameterValue", "Event destination is not provided.", 400);
        }
        if (destinationCount > 1) {
            throw new AwsException("InvalidParameterValue",
                    "Please provide only one destination with each request. Either a Firehose Destination "
                            + "or a Cloudwatch Destination or an SNS Destination or an EventBridge Destination.", 400);
        }
        if (dest.getKinesisFirehoseDestination() != null
                && (dest.getKinesisFirehoseDestination().getIamRoleArn() == null
                || dest.getKinesisFirehoseDestination().getIamRoleArn().isBlank()
                || dest.getKinesisFirehoseDestination().getDeliveryStreamArn() == null
                || dest.getKinesisFirehoseDestination().getDeliveryStreamArn().isBlank())) {
            throw new AwsException("InvalidParameterValue",
                    "KinesisFirehoseDestination requires both IamRoleArn and DeliveryStreamArn.",
                    400);
        }
        if (dest.getCloudWatchDestination() != null) {
            List<CloudWatchDimensionConfiguration> dims =
                    dest.getCloudWatchDestination().getDimensionConfigurations();
            if (dims == null || dims.isEmpty()) {
                throw new AwsException("InvalidParameterValue",
                        "CloudWatch metrics dimension configuration list cannot be empty.", 400);
            }
            for (int i = 0; i < dims.size(); i++) {
                CloudWatchDimensionConfiguration dim = dims.get(i);
                if (dim == null
                        || dim.getDimensionName() == null || dim.getDimensionName().isBlank()
                        || dim.getDimensionValueSource() == null
                        || dim.getDimensionValueSource().isBlank()
                        || dim.getDefaultDimensionValue() == null
                        || dim.getDefaultDimensionValue().isBlank()) {
                    throw new AwsException("InvalidParameterValue",
                            "CloudWatchDestination dimension configurations require "
                                    + "DimensionName, DimensionValueSource, and DefaultDimensionValue "
                                    + "(missing on member " + (i + 1) + ").", 400);
                }
            }
        }
        if (dest.getPinpointDestination() != null
                && (dest.getPinpointDestination().getApplicationArn() == null
                || dest.getPinpointDestination().getApplicationArn().isBlank())) {
            throw new AwsException("InvalidParameterValue",
                    "Invalid Pinpoint application ARN provided: "
                            + dest.getPinpointDestination().getApplicationArn() + ".", 400);
        }
        if (dest.getEventBridgeDestination() != null) {
            validateEventBridgeDestination(dest.getEventBridgeDestination(), accountId, region);
        }
    }

    private void validateTargets(EventDestination dest, String configSetName, String accountId, String region,
                                 boolean v2) {
        validateSnsTopic(dest, configSetName, accountId, region, v2);
        validateFirehoseStream(dest, configSetName, accountId, region);
    }

    /**
     * Refuses a Firehose destination whose role SES cannot use for the configuration set, or whose stream does not
     * exist, each with its own message, in the order SES checks them (probed): a role that does not trust SES for the
     * set, then one whose policies do not let it put records to the stream, then a stream that does not exist.
     */
    private void validateFirehoseStream(EventDestination dest, String configSetName, String accountId,
                                        String region) {
        if (dest.getKinesisFirehoseDestination() == null) {
            return;
        }
        String roleArn = dest.getKinesisFirehoseDestination().getIamRoleArn();
        String streamArn = dest.getKinesisFirehoseDestination().getDeliveryStreamArn();
        switch (eventPublisher.eventDestinationStreamAccess(roleArn, streamArn, configSetName, accountId, region)) {
            case CANNOT_ASSUME -> throw new AwsException(INVALID_FIREHOSE_DESTINATION,
                    "Could not assume IAM role <" + roleArn + ">.", 400);
            case CANNOT_ACCESS -> throw new AwsException(INVALID_FIREHOSE_DESTINATION,
                    "Could not access Kinesis Firehose Stream <" + streamArn + "> using IAM role <" + roleArn + ">",
                    400);
            case NOT_FOUND -> throw new AwsException(INVALID_FIREHOSE_DESTINATION,
                    "Kinesis Firehose Stream <" + streamArn + "> not found.", 400);
            case USABLE -> {
            }
        }
    }

    /**
     * The permissions a refusal tells the caller to grant SES, as SES words them: "the sns:Publish permission", "the
     * kms:GenerateDataKey and kms:Decrypt permissions".
     */
    private static String permissions(List<String> actions) {
        return String.join(" and ", actions) + (actions.size() == 1 ? " permission" : " permissions");
    }

    // Probed against SES: each way a topic can be unusable has its own message, the same on
    // v1 and v2 except for a missing or empty value, and a disabled destination is checked too.
    // AWS answers a topic of an unknown account with "No account can be found for SNS topic";
    // Floci cannot tell an unknown account from a missing topic and answers "not found".
    private void validateSnsTopic(EventDestination dest, String configSetName, String accountId,
                                  String region, boolean v2) {
        if (dest.getSnsDestination() == null) {
            return;
        }
        String given = dest.getSnsDestination().getTopicArn();
        if (given == null || given.isEmpty()) {
            throw new AwsException(INVALID_SNS_DESTINATION, v2
                    ? "Invalid topic ARN provided: " + given + "."
                    : "Invalid ARN provided: topic ARN = .", 400);
        }
        // Probed: SES judges the value without its padding, and refuses the padding itself last.
        String topicArn = given.strip();
        AwsArnUtils.Arn arn = snsTopicArn(topicArn);
        if (!arn.partition().equals(regionResolver.partitionForRegion(region))
                || !SNS_TOPIC_NAME.matcher(arn.resource()).matches()) {
            throw new AwsException(INVALID_SNS_DESTINATION, "Invalid parameter for SNS topic <" + topicArn
                    + ">. Verify the SNS topic configuration is correct.", 400);
        }
        if (!arn.region().equals(region)) {
            throw new AwsException(INVALID_SNS_DESTINATION,
                    "SNS topic must be located in same region as SES <" + region + ">", 400);
        }
        SesServiceAccess.TopicAccess access =
                eventPublisher.eventDestinationTopicAccess(topicArn, configSetName, accountId, region);
        if (access == SesServiceAccess.TopicAccess.NOT_FOUND) {
            throw new AwsException(INVALID_SNS_DESTINATION, "SNS topic <" + topicArn + "> not found.", 400);
        }
        if (access == SesServiceAccess.TopicAccess.DENIED) {
            throw new AwsException(INVALID_SNS_DESTINATION, "Access denied to SNS topic <" + topicArn
                    + ">. Verify the SNS topic policy grants Amazon SES the "
                    + permissions(IamAuthorizedActions.grantedTo("ses", "sns")) + ".", 400);
        }
        if (access == SesServiceAccess.TopicAccess.KEY_DENIED) {
            throw new AwsException(INVALID_SNS_DESTINATION, "Access denied to KMS key for SNS topic <" + topicArn
                    + ">. Verify the KMS key policy grants Amazon SES the "
                    + permissions(IamAuthorizedActions.topicKeyGrantedTo("ses")) + ".", 400);
        }
        if (!STORED_SNS_TOPIC_ARN.matcher(given).matches()) {
            throw v2
                    ? SmithyValidationErrors.badRequest(SmithyValidationErrors.pattern(
                            "destinations.1.member.snsTopicArn", given, STORED_SNS_TOPIC_ARN.pattern()))
                    : new AwsException(INVALID_SNS_DESTINATION, "Invalid SNSDestination", 400);
        }
    }

    private static AwsArnUtils.Arn snsTopicArn(String topicArn) {
        if (AwsArnUtils.isArnFor(topicArn, "sns")) {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(topicArn);
            if (AwsPartitions.find(arn.partition()).isPresent()
                    && arn.region().matches("[a-z0-9-]*")
                    && arn.accountId().matches("[0-9]{12}")) {
                return arn;
            }
        }
        throw new AwsException(INVALID_SNS_DESTINATION, "Invalid SNS topic ARN <" + topicArn
                + "> should have the form <arn:aws:sns:region:[account-id]:[topic-name]>", 400); // partition-literal: AWS's fixed wording
    }

    // SES publishes email events only to the default EventBridge bus of the configuration set's
    // account and region. Probed 2026-11-18: each way the ARN can miss that has its own message.
    // The probe broke one thing per call, so the order of the checks is Floci's. "Wrongly formatted"
    // was seen for an SNS topic ARN only; the other shapes it answers here are Floci's reading. A
    // missing or blank value never reached SES (the AWS CLI refuses it), so that message is Floci's.
    private static void validateEventBridgeDestination(
            EventBridgeDestination eventBridge, String accountId, String region) {
        String busArn = eventBridge.getEventBusArn();
        if (busArn == null || busArn.isBlank()) {
            throw new AwsException("InvalidParameterValue",
                    "EventBridgeDestination requires a non-blank EventBusArn.", 400);
        }
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(busArn);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterValue", "Invalid event bus ARN provided.", 400);
        }
        if (!arn.partition().matches(AwsArnUtils.PARTITION_REGEX)
                || arn.region().isBlank()
                || !arn.accountId().matches("[0-9]{12}")
                || !"events".equals(arn.service())
                || !arn.resource().startsWith(EVENT_BUS_RESOURCE_PREFIX)) {
            throw invalidEventBridgeDestination("event-bus ARN is wrongly formatted");
        }
        if (!arn.accountId().equals(accountId)) {
            throw invalidEventBridgeDestination("cross account is not supported.");
        }
        if (!arn.region().equals(region)) {
            throw invalidEventBridgeDestination("must be in region <" + region + ">.");
        }
        if (!DEFAULT_EVENT_BUS_RESOURCE.equals(arn.resource())) {
            throw invalidEventBridgeDestination("must be default bus.");
        }
    }

    private static AwsException invalidEventBridgeDestination(String reason) {
        return new AwsException("InvalidParameterValue", "Invalid Event Bridge destination, " + reason, 400);
    }

    private static int countDestinations(EventDestination dest) {
        int count = 0;
        if (dest.getSnsDestination() != null) {
            count++;
        }
        if (dest.getCloudWatchDestination() != null) {
            count++;
        }
        if (dest.getKinesisFirehoseDestination() != null) {
            count++;
        }
        if (dest.getEventBridgeDestination() != null) {
            count++;
        }
        if (dest.getPinpointDestination() != null) {
            count++;
        }
        return count;
    }

    static void validateName(String name) {
        if (name == null || name.isEmpty()) {
            throw new AwsException("InvalidParameterValue",
                    "The configuration set name must be specified.", 400);
        }
        SesNames.requireMaxLength(name, "InvalidParameterValue", "Configuration set name");
        SesNames.requireAllowedCharacters(name, "InvalidParameterValue", "Invalid configuration set name");
    }

    private static String configSetKey(String region, String name) {
        validateName(name);
        return "configSet::" + region + "::" + name;
    }
}
