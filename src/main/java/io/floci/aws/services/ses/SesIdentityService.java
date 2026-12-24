package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.HostedZone;
import io.floci.aws.services.route53.model.ResourceRecord;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import io.floci.aws.services.ses.model.Identity;
import io.floci.aws.services.ses.model.Tag;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Duration;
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
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Email and domain identities, extracted from {@link SesService} as the last store of the
 * store-based domain split: the store, key derivation and whitespace validation, verification
 * (email and domain), listing, MAIL FROM and notification settings, the CVET pending registration,
 * the ARN-dispatched identity tagging, and the DKIM state machine (token generation, signing
 * attributes, the Route53-backed record detection with its lookup cache) live here.
 *
 * <p>The remaining boundary follows the cross-domain seams: the default-configuration-set
 * association and the send-path reads stay in the facade and reach the store through
 * {@link #find}/{@link #save}. The facade also keeps the tenant delete-guard and the policy
 * cascade around {@link #delete}.
 */
@ApplicationScoped
public class SesIdentityService implements SesTaggable {

    public static final String DKIM_SIGNING_HOSTED_ZONE = "dkim.amazonses.com";

    private static final Logger LOG = Logger.getLogger(SesIdentityService.class);

    private static final Duration DKIM_LOOKUP_CACHE_TTL = Duration.ofSeconds(5);

    private final StorageBackend<String, Identity> identityStore;
    // Null means DNS lookup disabled: DKIM records are then never detected and statuses stay Pending.
    private final Route53Service route53Service;
    private final Clock clock;
    private final ConcurrentHashMap<String, DkimLookupCacheEntry> dkimLookupCache = new ConcurrentHashMap<>();
    // Serializes every identity check-then-put (v2 CreateEmailIdentity, the v1 verify family, the
    // CVET pending registration, and the notification settings, which SES also changes on its own
    // when it cannot publish to a topic) so concurrent writers can't lose each other's writes
    // (InMemoryStorage only makes each individual operation thread-safe).
    private final Object identityCreationLock = new Object();

    @Inject
    public SesIdentityService(StorageFactory storageFactory, Route53Service route53Service, Clock clock) {
        this(storageFactory.create("ses", "ses-identities.json",
                new TypeReference<Map<String, Identity>>() {}), route53Service, clock);
    }

    SesIdentityService(StorageBackend<String, Identity> identityStore,
                       Route53Service route53Service, Clock clock) {
        this.identityStore = identityStore;
        this.route53Service = route53Service;
        this.clock = clock;
    }

    public Identity verifyEmailIdentity(String emailAddress, String region) {
        validateIdentityWhitespace(emailAddress, "Email address");
        if (emailAddress == null || emailAddress.isBlank()) {
            throw new AwsException("InvalidParameterValue", "Email address is required.", 400);
        }
        String key = identityKey(region, emailAddress);
        Identity identity;
        synchronized (identityCreationLock) {
            Identity existing = identityStore.get(key).orElse(null);
            if (existing != null) {
                return existing;
            }
            identity = new Identity(emailAddress, "EmailAddress");
            identityStore.put(key, identity);
        }
        LOG.infov("Verified email identity: {0} in region {1}", emailAddress, region);
        return identity;
    }

    public Identity verifyDomainIdentity(String domain, String region) {
        validateIdentityWhitespace(domain, "Domain");
        if (domain == null || domain.isBlank()) {
            throw new AwsException("InvalidParameterValue", "Domain is required.", 400);
        }
        String key = identityKey(region, domain);
        Identity identity;
        synchronized (identityCreationLock) {
            Identity existing = identityStore.get(key).orElse(null);
            if (existing != null) {
                return existing;
            }
            identity = newDomainIdentity(domain);
            identityStore.put(key, identity);
        }
        LOG.infov("Verified domain identity: {0} in region {1}", domain, region);
        return identity;
    }

    private Identity newDomainIdentity(String domain) {
        Identity identity = new Identity(domain, "Domain");
        regenerateDkimTokens(identity);
        identity.setVerificationStatus("Pending");
        identity.setDkimEnabled(true);
        // The create response reports DKIM verification as NotStarted (SES hasn't begun tracking the
        // CNAMEs yet); the first Get/List refresh transitions it to Pending. Matches AWS, where
        // CreateEmailIdentity returns NOT_STARTED but a subsequent GetEmailIdentity returns PENDING.
        identity.setDkimVerificationStatus("NotStarted");
        return identity;
    }

    /**
     * v2 CreateEmailIdentity: builds the complete identity (default configuration set and tags
     * included) and persists it with a single write, so a failing validation leaves nothing behind,
     * matching real SESv2 where the whole call fails and no resource is created (probe-confirmed
     * 2026-09-06: a failed create leaves a 404 behind, not a half-created identity). The validation
     * order is probe-confirmed too: AlreadyExists, then tag validation, then the caller-supplied
     * configuration-set existence check (cross-domain, so the facade passes it in), then the write.
     * The lock closes the check-then-put race where two concurrent creates for the same identity
     * would both return 200; the loser now gets the AlreadyExists error, as on AWS.
     */
    public Identity createEmailIdentity(String emailIdentity, String configurationSetName,
                                        List<Tag> tags, String region,
                                        Runnable configurationSetExistsCheck) {
        // Validate with the wording the pre-atomic path produced (the verify methods' field names),
        // so the key derivation's generic "Identity" message never surfaces on this API.
        validateIdentityWhitespace(emailIdentity,
                emailIdentity != null && emailIdentity.contains("@") ? "Email address" : "Domain");
        String key = identityKey(region, emailIdentity);
        Identity identity;
        synchronized (identityCreationLock) {
            if (identityStore.get(key).isPresent()) {
                throw new AwsException("AlreadyExistsException",
                        "Email identity " + emailIdentity + " already exist.", 400);
            }
            SesTags.validate(tags);
            if (configurationSetExistsCheck != null) {
                configurationSetExistsCheck.run();
            }
            identity = emailIdentity.contains("@")
                    ? new Identity(emailIdentity, "EmailAddress")
                    : newDomainIdentity(emailIdentity);
            if (configurationSetName != null) {
                identity.setConfigurationSetName(configurationSetName);
            }
            if (tags != null) {
                identity.setTags(tags);
            }
            identityStore.put(key, identity);
        }
        LOG.infov("Created email identity: {0} in region {1}", emailIdentity, region);
        return identity;
    }

    public Identity getIdentityVerificationAttributes(String identityValue, String region) {
        Identity identity = identityStore.get(identityKey(region, identityValue)).orElse(null);
        return refreshIdentityState(identity, region);
    }

    /**
     * True when the address itself, its domain or one of that domain's parents is a verified
     * identity: "if you create and verify an identity for example.com, you don't need to create
     * separate identities for a.example.com, a.b.example.com, user@example.com, user@a.example.com".
     * The walk stops before a bare top-level domain.
     */
    public boolean isVerifiedSender(String fromEmail, String region) {
        return fromEmail != null && coveringNames(fromEmail).stream()
                .anyMatch(name -> isIdentityVerified(name, region));
    }

    /**
     * Whether the identity {@code identity} covers the mailbox {@code address}: it is the
     * mailbox's own, or the domain the mailbox is in or a parent domain of it short of the bare
     * top-level label, as the sender check walks them ({@link #isVerifiedSender}). A domain is
     * compared as DNS compares one, ignoring case; a mailbox's local part is compared as it is.
     */
    static boolean covers(String identity, String address) {
        return coveringNames(identityName(address)).contains(identityName(identity));
    }

    /**
     * The names of the identities covering the mailbox {@code address}: the address itself, then the domain after its
     * last {@code @}, as a quoted local part may hold one ({@code "a@b"@example.com}), and each parent of it, longest
     * first, stopping before the bare top-level label. The one walk the sender check ({@link #isVerifiedSender}) and an
     * identity's cover ({@link #covers}) read, so the two cannot disagree about which identity covers an address.
     */
    private static List<String> coveringNames(String address) {
        List<String> names = new ArrayList<>(List.of(address));
        int at = address.lastIndexOf('@');
        if (at < 0 || at == address.length() - 1) {
            return names;
        }
        String domain = address.substring(at + 1);
        names.add(domain);
        int dot = domain.indexOf('.');
        while (dot >= 0 && domain.indexOf('.', dot + 1) >= 0) {
            domain = domain.substring(dot + 1);
            names.add(domain);
            dot = domain.indexOf('.');
        }
        return names;
    }

    /** An identity or a mailbox, its domain in lower case: the form {@link #covers} compares. */
    private static String identityName(String value) {
        int at = value.lastIndexOf('@');
        return at < 0 ? value.toLowerCase(Locale.ROOT)
                : value.substring(0, at + 1) + value.substring(at + 1).toLowerCase(Locale.ROOT);
    }

    boolean isIdentityVerified(String identity, String region) {
        Identity id = getIdentityVerificationAttributes(identity, region);
        return id != null && "Success".equals(id.getVerificationStatus());
    }

    /**
     * The cursor is the identity name and carries no type filter: a token taken with
     * {@code IdentityType=Domain} continues the unfiltered list when reused without the filter, as
     * on SES.
     */
    public PaginatedResult<Identity> listIdentities(String identityType, String region, SesListPaging paging,
                                                    Integer pageSize, String nextToken) {
        return paging.page(region, listIdentities(identityType, region), Identity::getIdentity, pageSize,
                nextToken);
    }

    /** By name, the order Floci settles on where SES's own varies between calls. */
    public List<Identity> listIdentities(String identityType, String region) {
        return identityStore.scan(k -> k.startsWith(keyPrefix(region))).stream()
                .filter(i -> identityType == null || identityType.isBlank()
                        || identityType.equals(i.getIdentityType()))
                .sorted(Comparator.comparing(Identity::getIdentity))
                .toList();
    }

    /**
     * ListEmailIdentities, probed 2026-10-03. The controller has already checked the filter's keys
     * and values; SES then checks the page size, the name, the type and the status, and last the
     * token. The name is trimmed and found anywhere in the identity without regard to case, the keys
     * combine, and a token is bound to the filter it came from, though not to the name's case.
     */
    public PaginatedResult<Identity> listV2Identities(String region, Map<String, String> filter,
                                                      Integer pageSize, String nextToken) {
        SesListPaging paging = filter.isEmpty()
                ? SesListPaging.V2_LIST_EMAIL_IDENTITIES
                : SesListPaging.V2_LIST_EMAIL_IDENTITIES_FILTERED;
        // Validated here as well as in page() so the size error wins over the filter's values.
        paging.checkRequest(pageSize, nextToken);
        String name = v2FilterName(filter.get("IDENTITY_NAME_CONTAINS"));
        String type = v2FilterType(filter.get("IDENTITY_TYPE"));
        String status = v2FilterStatus(filter.get("VERIFICATION_STATUS"));
        List<Identity> matching = listIdentities(type, region).stream()
                .filter(i -> name == null || i.getIdentity().toLowerCase(Locale.ROOT).contains(name))
                .map(i -> status == null ? i : withCurrentStatus(i, region))
                .filter(i -> status == null || status.equals(i.getVerificationStatus()))
                .toList();
        // The name goes last: the type and status values never hold the separator, so no name can
        // pass for another filter.
        String scope = filter.isEmpty() ? ""
                : Objects.toString(type, "") + "/" + Objects.toString(status, "") + "/" + Objects.toString(name, "");
        return paging.page(region, scope, matching, Identity::getIdentity, pageSize, nextToken);
    }

    /** Only a domain that is not yet verified can still change status, through its DKIM records. */
    Identity withCurrentStatus(Identity identity, String region) {
        if ("Domain".equals(identity.getIdentityType()) && !"Success".equals(identity.getVerificationStatus())) {
            Identity refreshed = refreshIdentityState(identity, region);
            return refreshed == null ? identity : refreshed;
        }
        return identity;
    }

    private static String v2FilterName(String value) {
        if (value == null) {
            return null;
        }
        String name = value.trim();
        int length = name.codePointCount(0, name.length());
        if (length < 3) {
            throw new AwsException("BadRequestException",
                    "Filter IDENTITY_NAME_CONTAINS must be at least 3 characters.", 400);
        }
        if (length > 320) {
            throw new AwsException("BadRequestException",
                    "Filter IDENTITY_NAME_CONTAINS must be at most 320 characters.", 400);
        }
        return name.toLowerCase(Locale.ROOT);
    }

    /** MANAGED_DOMAIN is in the model's enum, but SES refuses it as a filter. */
    private static String v2FilterType(String value) {
        if (value == null) {
            return null;
        }
        return switch (value) {
            case "EMAIL_ADDRESS" -> "EmailAddress";
            case "DOMAIN" -> "Domain";
            default -> throw new AwsException("BadRequestException",
                    "Invalid identity type <" + value + "> in filter.", 400);
        };
    }

    /** SES maps NOT_STARTED to its own name before refusing it, and words that refusal differently. */
    private static String v2FilterStatus(String value) {
        if (value == null) {
            return null;
        }
        return switch (value) {
            case "PENDING" -> "Pending";
            case "SUCCESS" -> "Success";
            case "FAILED" -> "Failed";
            case "TEMPORARY_FAILURE" -> "TemporaryFailure";
            case "NOT_STARTED" -> throw new AwsException("BadRequestException",
                    "Invalid verification status <NotStarted>.", 400);
            default -> throw new AwsException("BadRequestException",
                    "Invalid verification status <" + value + "> in filter.", 400);
        };
    }

    public List<String> getVerifiedEmailAddresses(String region) {
        List<Identity> all = identityStore.scan(k -> k.startsWith(keyPrefix(region)));
        List<String> emails = new ArrayList<>();
        for (Identity identity : all) {
            if ("EmailAddress".equals(identity.getIdentityType())
                    && "Success".equals(identity.getVerificationStatus())) {
                emails.add(identity.getIdentity());
            }
        }
        return emails;
    }

    /**
     * Deletes the identity's record and any aliased records whose stored identity value matches,
     * and invalidates the DKIM lookup cache. The facade wraps this with the tenant delete-guard
     * and the sending-authorization policy cascade.
     */
    public void delete(String identityValue, String region) {
        identityStore.delete(identityKey(region, identityValue));
        invalidateDkimLookupCache(region, identityValue);

        List<String> keys = new ArrayList<>(identityStore.keys().stream()
                .filter(k -> k.startsWith(keyPrefix(region)))
                .toList());
        for (String storedKey : keys) {
            Identity storedIdentity = identityStore.get(storedKey).orElse(null);
            if (storedIdentity != null && identityValue.equals(storedIdentity.getIdentity())) {
                identityStore.delete(storedKey);
            }
        }
    }

    public void setMailFromDomain(String identityValue, String mailFromDomain,
                                  String behaviorOnMxFailure, String region) {
        String normalizedBehavior = null;
        if (behaviorOnMxFailure != null) {
            if (!"UseDefaultValue".equals(behaviorOnMxFailure)
                    && !"RejectMessage".equals(behaviorOnMxFailure)) {
                throw SmithyValidationErrors.validationError(
                        "Value at 'behaviorOnMXFailure' failed to satisfy "
                                + "constraint: Member must satisfy enum value set: [RejectMessage, UseDefaultValue]");
            }
            normalizedBehavior = behaviorOnMxFailure;
        }
        boolean clearing = mailFromDomain == null || mailFromDomain.isEmpty();
        if (!clearing && mailFromDomain.isBlank()) {
            throw new AwsException("InvalidParameterValue",
                    "MailFromDomain must be a domain or an empty string to clear; whitespace is not accepted.", 400);
        }
        String key = identityKey(region, identityValue);
        Identity identity = identityStore.get(key)
                .orElseThrow(() -> new AwsException("InvalidParameterValue",
                        "Identity <" + identityValue + "> does not exist.", 400));
        identity.setMailFromDomain(clearing ? null : mailFromDomain);
        identity.setMailFromDomainStatus(clearing ? "Pending" : "Success");
        if (clearing) {
            identity.setBehaviorOnMxFailure("UseDefaultValue");
        } else if (normalizedBehavior != null) {
            identity.setBehaviorOnMxFailure(normalizedBehavior);
        }
        identityStore.put(key, identity);
        LOG.infov("Updated MAIL FROM domain for {0}: domain={1}, behavior={2}",
                identityValue, mailFromDomain, normalizedBehavior);
    }

    public Identity getMailFromAttributes(String identityValue, String region) {
        return identityStore.get(identityKey(region, identityValue)).orElse(null);
    }

    /** Registers the CVET recipient as a pending email identity when it is not already known. */
    public void markPendingEmailIdentity(String emailAddress, String region) {
        String key = identityKey(region, emailAddress);
        synchronized (identityCreationLock) {
            if (identityStore.get(key).isPresent()) {
                return;
            }
            Identity identity = new Identity(emailAddress, "EmailAddress");
            identity.setVerificationStatus("Pending");
            identityStore.put(key, identity);
        }
        LOG.infov("SES custom verification email registered pending identity {0} in region {1}",
                emailAddress, region);
    }

    static final List<String> NOTIFICATION_TYPES = List.of("Bounce", "Complaint", "Delivery");

    /**
     * Probed: SES answers in this order. The members the model requires come first, reported
     * together; then the shape of the identity, where an empty value and one with whitespace around
     * it are refused; then the topic; and only then whether the identity exists, so a bad topic on
     * an unknown identity reports the topic. Every topic SES cannot use (malformed, missing, in
     * another region, or one whose policy refuses SES) gets the same message, an empty value is
     * refused instead of clearing, and only an absent {@code SnsTopic} clears the setting. A
     * refused call leaves the stored topic as it was.
     *
     * @param publishableTopic whether SES may publish to the topic for this identity
     */
    public void setIdentityNotificationTopic(String identityValue, String notificationType,
                                             String snsTopic, String region,
                                             Predicate<String> publishableTopic) {
        List<String> violations = new ArrayList<>();
        if (identityValue == null) {
            violations.add(SmithyValidationErrors.notNullWithoutValue("identity"));
        }
        if (notificationType == null) {
            violations.add(SmithyValidationErrors.notNullWithoutValue("notificationType"));
        } else if (!NOTIFICATION_TYPES.contains(notificationType)) {
            violations.add(SmithyValidationErrors.Violations.WITHOUT_VALUES.notInEnum(
                    notificationType, "notificationType", NOTIFICATION_TYPES));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationError(violations);
        }
        if (identityValue.isBlank() || !identityValue.equals(identityValue.strip())) {
            throw new AwsException("InvalidParameterValue", "Identity " + identityValue
                    + " is invalid. Must be a valid email address or domain or identity ARN.", 400);
        }
        if (snsTopic != null) {
            if (snsTopic.isBlank()) {
                throw new AwsException("InvalidParameterValue", "SNS topic cannot be empty.", 400);
            }
            if (!publishableTopic.test(snsTopic)) {
                throw new AwsException("InvalidParameterValue", "SNS topic " + snsTopic + " is invalid.", 400);
            }
        }
        synchronized (identityCreationLock) {
            Identity identity = identityStore.get(identityKey(region, identityValue))
                    .orElseThrow(() -> new AwsException("InvalidParameterValue",
                            "Identity " + identityValue
                                    + " is invalid. Must be a verified email address or domain.", 400));
            if (snsTopic != null) {
                identity.getNotificationAttributes().put(notificationType + "Topic", snsTopic);
            } else {
                identity.getNotificationAttributes().remove(notificationType + "Topic");
            }
            identityStore.put(identityKey(region, identityValue), identity);
        }
    }

    /**
     * What SES does when it cannot publish an identity's notification because the topic is gone or no
     * longer lets SES publish to it: it "removes the configuration for that topic if it's been
     * configured for bounces or complaints", leaves a delivery setting in place, and turns email
     * feedback forwarding back on (SES Developer Guide, "Configuring Amazon SNS notifications for
     * Amazon SES"). So every bounce or complaint setting of the identity that names {@code topicArn}
     * goes, whichever notification failed, while one changed to another topic since is kept. SES also
     * emails the owner about the change, which Floci does not send.
     */
    public void dropRefusedNotificationTopic(String identityValue, String topicArn, String region) {
        String key = identityKey(region, identityValue);
        synchronized (identityCreationLock) {
            Identity identity = identityStore.get(key).orElse(null);
            if (identity == null) {
                return;
            }
            boolean removed = false;
            for (String type : List.of("Bounce", "Complaint")) {
                if (identity.getNotificationAttributes().remove(type + "Topic", topicArn)) {
                    removed = true;
                }
            }
            if (!removed) {
                return;
            }
            identity.setFeedbackForwardingEnabled(true);
            identityStore.put(key, identity);
        }
        LOG.infov("Removed topic {0}, which SES may not publish to, from the bounce and complaint settings of {1}"
                + " and enabled feedback forwarding", topicArn, identityValue);
    }

    public Identity getIdentityNotificationAttributes(String identityValue, String region) {
        return identityStore.get(identityKey(region, identityValue)).orElse(null);
    }

    public void setFeedbackForwardingEnabled(String identityValue, boolean enabled, String region) {
        synchronized (identityCreationLock) {
            Identity identity = identityStore.get(identityKey(region, identityValue))
                    .orElseThrow(() -> new AwsException("InvalidParameterValue",
                            "Identity " + identityValue
                                    + " is invalid. Must be a verified email address or domain.", 400));
            identity.setFeedbackForwardingEnabled(enabled);
            identityStore.put(identityKey(region, identityValue), identity);
        }
        LOG.infov("Updated feedback forwarding for {0}: enabled={1}", identityValue, enabled);
    }

    public void setHeadersInNotificationsEnabled(String identityValue, String notificationType,
                                                 boolean enabled, String region) {
        if (notificationType == null || notificationType.isBlank()) {
            throw new AwsException("InvalidParameterValue",
                    "NotificationType is required.", 400);
        }
        if (!NOTIFICATION_TYPES.contains(notificationType)) {
            throw SmithyValidationErrors.validationError(
                    SmithyValidationErrors.Violations.WITHOUT_VALUES.notInEnum(
                            notificationType, "notificationType", NOTIFICATION_TYPES));
        }
        synchronized (identityCreationLock) {
            Identity identity = identityStore.get(identityKey(region, identityValue))
                    .orElseThrow(() -> new AwsException("InvalidParameterValue",
                            "Identity " + identityValue
                                    + " is invalid. It must be a verified email address or domain.", 400));
            identity.getHeadersInNotificationsEnabled().put(notificationType, enabled);
            identityStore.put(identityKey(region, identityValue), identity);
        }
        LOG.infov("Updated headers-in-notifications for {0}: {1}={2}",
                identityValue, notificationType, enabled);
    }

    /**
     * The default configuration set the identity records in the account, read in place as {@link #storedTags} reads
     * the identity, as {@link #defaultConfigurationSetName} reads it; empty where it records none, or for a value
     * naming no identity, blank or with leading or trailing whitespace, which an identity's name never has.
     */
    public Optional<String> storedConfigurationSetName(String identityValue, String region, String accountId) {
        if (identityValue == null || identityValue.isBlank() || !identityValue.equals(identityValue.strip())) {
            return Optional.empty();
        }
        return AccountAwareStorageBackend.readInAccount(identityStore, accountId, identityKey(region, identityValue))
                .flatMap(SesIdentityService::defaultConfigurationSetName);
    }

    /**
     * The default configuration set {@code identity} records, the one a send from it naming none uses; empty where it
     * records none. The send's reading and IAM's ({@link #storedConfigurationSetName}) both take it from here, so
     * they pick the same set.
     */
    public static Optional<String> defaultConfigurationSetName(Identity identity) {
        return Optional.ofNullable(identity.getConfigurationSetName()).filter(name -> !name.isEmpty());
    }

    @Override
    public List<Tag> storedTags(String identityValue, String region, String accountId) {
        return AccountAwareStorageBackend.readInAccount(identityStore, accountId, identityKey(region, identityValue))
                .map(Identity::getTags)
                .<List<Tag>>map(ArrayList::new)
                .orElse(List.of());
    }

    @Override
    public List<Tag> listTags(String identityValue, String region) {
        return new ArrayList<>(requireForTags(identityValue, region).getTags());
    }

    @Override
    public void tag(String identityValue, String region, List<Tag> newTags) {
        Identity identity = requireForTags(identityValue, region);
        identity.setTags(SesTags.merge(identity.getTags(), newTags));
        identityStore.put(identityKey(region, identityValue), identity);
        LOG.infov("Tagged SES identity: {0} (region {1}, +{2} tags)", identityValue, region, newTags.size());
    }

    @Override
    public void untag(String identityValue, String region, List<String> tagKeys) {
        Identity identity = requireForTags(identityValue, region);
        Set<String> toRemove = new HashSet<>(tagKeys);
        // Copy-on-write: the stored list may be immutable, and unlocked readers iterate it.
        List<Tag> remaining = new ArrayList<>(identity.getTags());
        remaining.removeIf(t -> toRemove.contains(t.key()));
        identity.setTags(remaining);
        identityStore.put(identityKey(region, identityValue), identity);
        LOG.infov("Untagged SES identity: {0} (region {1}, -{2} keys)", identityValue, region, tagKeys.size());
    }

    private Identity requireForTags(String identityValue, String region) {
        return identityStore.get(identityKey(region, identityValue))
                .orElseThrow(() -> new AwsException("NotFoundException",
                        "No EmailIdentity present with name: " + identityValue, 404));
    }

    // ──────────────────────── DKIM (second stage) ────────────────────────

    public void setDkimAttributes(String identityValue, boolean signingEnabled, String region) {
        if (identityValue == null || identityValue.isBlank()) {
            throw new AwsException("InvalidParameterValue", "Identity is required.", 400);
        }
        // DKIM is a domain concept and an email reports its parent domain's DKIM (via effectiveDkimSource),
        // so toggling DKIM on an email whose parent domain is a registered identity is a no-op that leaves
        // the domain untouched, matching real AWS, regardless of whether the email identity itself exists.
        if (identityValue.contains("@")) {
            String domain = identityValue.substring(identityValue.indexOf('@') + 1);
            if (identityStore.get(identityKey(region, domain)).isPresent()) {
                return;
            }
        }
        Identity identity = identityStore.get(identityKey(region, identityValue)).orElse(null);
        if (identity == null) {
            String domain = identityValue.contains("@")
                    ? identityValue.substring(identityValue.indexOf('@') + 1)
                    : identityValue;
            // v1-native code; the v2 controller remaps InvalidParameterValue -> BadRequestException.
            throw new AwsException("InvalidParameterValue",
                    "Domain " + domain + " is not verified for DKIM signing.", 400);
        }

        // Only toggle the signing flag. DkimVerificationStatus tracks DNS record detection (via the
        // Route53 lookup in refreshIdentityState), not the enabled flag, matching real AWS, where
        // SetIdentityDkimEnabled / PutEmailIdentityDkimAttributes leave the verification status alone.
        identity.setDkimEnabled(signingEnabled);
        identityStore.put(identityKey(region, identityValue), identity);
        LOG.infov("Updated DKIM attributes for {0}: signingEnabled={1}", identityValue, signingEnabled);
    }

    private List<String> generateDkimTokens() {
        List<String> tokens = new ArrayList<>(3);
        for (int i = 0; i < 3; i++) {
            tokens.add(UUID.randomUUID().toString().replace("-", ""));
        }
        return tokens;
    }

    /**
     * Generates a fresh Easy DKIM token set and records the key length / generation timestamp. New
     * tokens mean the previously published CNAMEs no longer match, so the verification status resets
     * to Pending (re-detected via the Route53 lookup) and the origin returns to AWS_SES. Only meaningful
     * for domain identities; refreshIdentityState re-upgrades to Success once the new records exist.
     */
    private void regenerateDkimTokens(Identity identity) {
        identity.setDkimTokens(generateDkimTokens());
        identity.setDkimCurrentSigningKeyLength(identity.getDkimNextSigningKeyLength());
        identity.setDkimLastKeyGenerationTimestamp(Instant.now(clock));
        identity.setDkimSigningAttributesOrigin("AWS_SES");
        // The new tokens' CNAMEs aren't detected yet, so DKIM verification resets to Pending. The
        // identity's own verification is NOT revoked by a key rotation (matching AWS): keep Success
        // when already verified; a not-yet-verified identity stays Pending.
        identity.setDkimVerificationStatus("Pending");
        if (!"Success".equals(identity.getVerificationStatus())) {
            identity.setVerificationStatus("Pending");
        }
    }

    /**
     * v1 VerifyDomainDkim: returns the domain identity's DKIM tokens (3), generating them if needed.
     * Tokens are stable across calls (AWS does not regenerate them). The domain is registered as a
     * pending identity if it does not exist yet, matching AWS's lenient behavior (VerifyDomainDkim
     * starts DKIM setup for any domain).
     */
    public List<String> verifyDomainDkim(String domain, String region) {
        validateIdentityWhitespace(domain, "Domain");
        if (domain == null || domain.isBlank()) {
            throw new AwsException("InvalidParameterValue", "Domain is required.", 400);
        }
        if (domain.contains("@")) {
            // Domain-only action: an email-shaped value must not create an email-valued "Domain".
            throw new AwsException("InvalidParameterValue", "Domain " + domain + " is invalid.", 400);
        }
        Identity identity;
        synchronized (identityCreationLock) {
            identity = identityStore.get(identityKey(region, domain)).orElse(null);
            if (identity == null) {
                identity = new Identity(domain, "Domain");
                identity.setVerificationStatus("Pending");
                identity.setDkimEnabled(true);
                identity.setDkimVerificationStatus("Pending");
            }
            if (!hasDkimTokens(identity)) {
                regenerateDkimTokens(identity);
            }
            identityStore.put(identityKey(region, domain), identity);
        }
        LOG.infov("VerifyDomainDkim: {0} (region {1})", domain, region);
        return identity.getDkimTokens();
    }

    /**
     * v2 PutEmailIdentityDkimSigningAttributes. AWS_SES (Easy DKIM): sets the next signing key length
     * and regenerates tokens when the length changes. EXTERNAL (BYODKIM): switches the origin and
     * clears the Easy DKIM tokens (the caller publishes its own selector, which Floci does not use for
     * signing). Returns the resulting DKIM status and tokens.
     */
    public DkimSigningResult putDkimSigningAttributes(String identityValue, String origin,
                                                      String signingSelector, String nextKeyLength,
                                                      String region) {
        // DKIM signing attributes are domain-level; AWS rejects a missing/blank value or an
        // email-address identity here (verified: all return the same 400 "must be a valid domain")
        // rather than mutating state that the email would just inherit back from its parent domain.
        if (identityValue == null || identityValue.isBlank() || identityValue.contains("@")) {
            throw new AwsException("BadRequestException",
                    "The EmailIdentity value must be a valid domain.", 400);
        }
        Identity identity = identityStore.get(identityKey(region, identityValue))
                .orElseThrow(() -> new AwsException("NotFoundException",
                        "The specified email identity, " + identityValue + ", does not exist.", 404));
        if ("EXTERNAL".equals(origin)) {
            identity.setDkimSigningAttributesOrigin("EXTERNAL");
            // Clear the Easy DKIM tokens and reset the status: Floci can't verify a BYODKIM selector,
            // so leaving a prior Success/Pending with no tokens (and no Route53 detection path) would
            // be inconsistent.
            identity.setDkimTokens(new ArrayList<>());
            identity.setDkimVerificationStatus("Pending");
            LOG.infov("PutEmailIdentityDkimSigningAttributes(EXTERNAL): {0} selector={1}",
                    identityValue, signingSelector);
        } else {
            identity.setDkimSigningAttributesOrigin("AWS_SES");
            // DKIM tokens are a domain concept; only (re)generate them for a domain identity.
            if ("Domain".equals(identity.getIdentityType())) {
                if (nextKeyLength != null && !nextKeyLength.equals(identity.getDkimCurrentSigningKeyLength())) {
                    identity.setDkimNextSigningKeyLength(nextKeyLength);
                    regenerateDkimTokens(identity);
                } else if (!hasDkimTokens(identity)) {
                    regenerateDkimTokens(identity);
                }
            }
            LOG.infov("PutEmailIdentityDkimSigningAttributes(AWS_SES): {0} keyLength={1}",
                    identityValue, nextKeyLength);
        }
        identityStore.put(identityKey(region, identityValue), refreshIdentityState(identity, region));
        Identity src = effectiveDkimSource(identity, region);
        return new DkimSigningResult(src.getDkimVerificationStatus(),
                src.getDkimTokens() == null ? List.of() : src.getDkimTokens());
    }

    /** Carrier for the PutEmailIdentityDkimSigningAttributes response ({@code dkimStatus} is v1-native). */
    public record DkimSigningResult(String dkimStatus, List<String> dkimTokens) {}

    /**
     * Resolves which identity's DKIM state should be reported for {@code identity}. A domain reports
     * its own DKIM; an email address reports its parent domain's DKIM (SigningEnabled / Status /
     * Tokens all inherit from the domain), matching AWS. Falls back to the identity itself when the
     * parent domain is not a registered identity.
     */
    public Identity effectiveDkimSource(Identity identity, String region) {
        if (identity == null || !"EmailAddress".equals(identity.getIdentityType())) {
            return identity;
        }
        String addr = identity.getIdentity();
        int at = addr == null ? -1 : addr.indexOf('@');
        if (at < 0 || at == addr.length() - 1) {
            return identity;
        }
        Identity domainIdentity = identityStore.get(identityKey(region, addr.substring(at + 1))).orElse(null);
        return domainIdentity == null ? identity : refreshIdentityState(domainIdentity, region);
    }

    Identity refreshIdentityState(Identity identity, String region) {
        if (identity == null) {
            return null;
        }

        boolean changed = false;
        if ("Domain".equals(identity.getIdentityType()) && identity.getDkimTokens() == null) {
            regenerateDkimTokens(identity);
            changed = true;
        }

        if ("Domain".equals(identity.getIdentityType()) && hasDkimTokens(identity)) {
            changed |= normalizePendingDomainState(identity);
            // Upgrade identity- and DKIM-verification independently so that, e.g., after a key rotation
            // (which resets only DkimVerificationStatus while the identity stays verified), the DKIM
            // status can still return to Success once the new records are detected.
            // Only look up DNS when a status can still be upgraded: skip the (cached) Route53 check
            // once both identity- and DKIM-verification are already Success. DKIM verification tracks
            // DNS detection independently of the signing-enabled flag, so it can reach Success even
            // when DKIM signing is disabled, and can re-pend/re-upgrade after a key rotation.
            boolean needsUpgrade = !"Success".equals(identity.getVerificationStatus())
                    || !"Success".equals(identity.getDkimVerificationStatus());
            if (needsUpgrade && hasAllExpectedDkimRecords(identity, region)) {
                if (!"Success".equals(identity.getVerificationStatus())) {
                    identity.setVerificationStatus("Success");
                    changed = true;
                }
                if (!"Success".equals(identity.getDkimVerificationStatus())) {
                    identity.setDkimVerificationStatus("Success");
                    changed = true;
                }
            }
        }

        if ("Success".equals(identity.getVerificationStatus())) {
            invalidateDkimLookupCache(region, identity.getIdentity());
        }

        if (changed) {
            save(identity, region);
        }
        return identity;
    }

    private boolean hasDkimTokens(Identity identity) {
        return identity.getDkimTokens() != null && !identity.getDkimTokens().isEmpty();
    }

    private boolean normalizePendingDomainState(Identity identity) {
        boolean changed = false;
        if (!"Success".equals(identity.getVerificationStatus())
                && !"Pending".equals(identity.getVerificationStatus())) {
            identity.setVerificationStatus("Pending");
            changed = true;
        }
        // DKIM verification tracks DNS detection, not the signing-enabled flag, so a domain that has
        // begun tracking (NotStarted -> Pending) reports Pending on Get even while signing is disabled.
        if (!"Success".equals(identity.getDkimVerificationStatus())
                && !"Pending".equals(identity.getDkimVerificationStatus())) {
            identity.setDkimVerificationStatus("Pending");
            changed = true;
        }
        return changed;
    }

    private boolean hasAllExpectedDkimRecords(Identity identity, String region) {
        if (route53Service == null) {
            return false;
        }
        Instant now = Instant.now(clock);
        String cacheKey = dkimLookupCacheKey(region, identity);
        DkimLookupCacheEntry cached = dkimLookupCache.get(cacheKey);
        if (cached != null) {
            if (now.isBefore(cached.expiresAt())) {
                return cached.present();
            }
            dkimLookupCache.remove(cacheKey, cached);
        }

        boolean present = true;
        for (String token : identity.getDkimTokens()) {
            if (!hasExpectedDkimRecord(identity.getIdentity(), token)) {
                present = false;
                break;
            }
        }
        dkimLookupCache.put(cacheKey, new DkimLookupCacheEntry(present, now.plus(DKIM_LOOKUP_CACHE_TTL)));
        return present;
    }

    private boolean hasExpectedDkimRecord(String domain, String token) {
        String expectedName = normalizeDnsName(token + "._domainkey." + domain);
        String expectedValue = normalizeDnsName(token + "." + DKIM_SIGNING_HOSTED_ZONE);
        return recordSets("CNAME")
                .filter(recordSet -> expectedName.equals(normalizeDnsName(recordSet.getName())))
                .anyMatch(recordSet -> recordSet.getRecords() != null && recordSet.getRecords().stream()
                        .anyMatch(record -> record != null
                                && expectedValue.equals(normalizeDnsName(record.getValue()))));
    }

    /**
     * The names of the TXT record sets in every Route53 hosted zone, normalized as by
     * {@link #normalizeDnsName}: the stand-in for the public DNS lookups SES makes. Empty while DNS
     * lookup is disabled.
     */
    Set<String> txtRecordNames() {
        if (route53Service == null) {
            return Set.of();
        }
        return recordSets("TXT").map(recordSet -> normalizeDnsName(recordSet.getName()))
                .collect(Collectors.toSet());
    }

    /** Zone by zone, so a lookup that finds its record reads no further zones. */
    private Stream<ResourceRecordSet> recordSets(String type) {
        return route53Service.listHostedZones(null, Integer.MAX_VALUE).stream()
                .flatMap(zone -> zoneRecordSets(zone.getId()).stream())
                .filter(recordSet -> type.equalsIgnoreCase(recordSet.getType()));
    }

    /** A zone deleted after the zones were listed holds no records rather than failing the SES call. */
    private List<ResourceRecordSet> zoneRecordSets(String zoneId) {
        try {
            return route53Service.listResourceRecordSets(zoneId, null, null, Integer.MAX_VALUE);
        } catch (AwsException e) {
            if (!"NoSuchHostedZone".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Hosted zone {0} was deleted during an SES DNS lookup; skipping it", zoneId);
            return List.of();
        }
    }

    static String normalizeDnsName(String value) {
        if (value == null) {
            return "";
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        while (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private void invalidateDkimLookupCache(String region, String identityValue) {
        if (identityValue == null || identityValue.isBlank()) {
            return;
        }
        String cachePrefix = region + "::" + normalizeDnsName(identityValue) + "::";
        dkimLookupCache.keySet().removeIf(key -> key.startsWith(cachePrefix));
    }

    private String dkimLookupCacheKey(String region, Identity identity) {
        List<String> normalizedTokens = identity.getDkimTokens().stream()
                .map(SesIdentityService::normalizeDnsName)
                .sorted()
                .toList();
        return region + "::" + normalizeDnsName(identity.getIdentity()) + "::" + String.join(",", normalizedTokens);
    }

    private record DkimLookupCacheEntry(boolean present, Instant expiresAt) {}

    /**
     * Reads an identity without throwing, so the facade's default-configuration-set association and
     * send-path reads can keep their own error contracts.
     */
    public Optional<Identity> find(String identityValue, String region) {
        return identityStore.get(identityKey(region, identityValue));
    }

    /** Persists an identity mutated by the facade's cross-domain flows. */
    public void save(Identity identity, String region) {
        identityStore.put(identityKey(region, identity.getIdentity()), identity);
    }

    private static String keyPrefix(String region) {
        return "identity::" + region + "::";
    }

    static String identityKey(String region, String identity) {
        validateIdentityWhitespace(identity, "Identity");
        return "identity::" + region + "::" + identity;
    }

    static void validateIdentityWhitespace(String identity, String fieldName) {
        if (identity == null || identity.isBlank()) {
            return;
        }
        if (Character.isWhitespace(identity.charAt(0)) || Character.isWhitespace(identity.charAt(identity.length() - 1))) {
            throw new AwsException("InvalidParameterValue", fieldName + " must not contain leading or trailing whitespace.", 400);
        }
    }
}
