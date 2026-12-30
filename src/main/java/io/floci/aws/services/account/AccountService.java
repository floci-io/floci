package io.floci.aws.services.account;

import io.floci.aws.core.common.AccountEmails;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.account.model.AcceptedPrimaryEmail;
import io.floci.aws.services.account.model.AccountInformation;
import io.floci.aws.services.account.model.AlternateContact;
import io.floci.aws.services.account.model.ContactInformation;
import io.floci.aws.services.account.model.GovCloudAccount;
import io.floci.aws.services.account.model.PhoneVerification;
import io.floci.aws.services.account.model.PrimaryContact;
import io.floci.aws.services.account.model.PrimaryEmailUpdate;
import io.floci.aws.services.account.model.RegionStatus;
import io.floci.aws.services.organizations.AccountPlacementListener;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.organizations.model.Organization;
import io.floci.aws.services.organizations.model.OrganizationAccount;
import io.floci.aws.services.ses.SesService;
import io.floci.aws.services.ses.model.EmailContent;
import io.floci.aws.services.ses.model.SendEmailRequest;
import io.floci.aws.services.sns.SnsService;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

@ApplicationScoped
public class AccountService implements Resettable, StoredResourceArns, AccountPlacementListener {
    private static final String ACCOUNT_MANAGEMENT_SERVICE_PRINCIPAL = ServicePrincipals.of("account");
    private static final Set<String> COUNTRIES_REQUIRING_STATE_OR_REGION =
            Set.of("US", "CA", "GB", "DE", "JP", "IN", "BR");
    private static final String PRIMARY_CONTACT_KEY = "primary";
    private static final String ACCOUNT_NAME_KEY = "name";
    private static final String ACCOUNT_STATE_ACTIVE = "ACTIVE";
    private static final String JOINED_METHOD_CREATED = "CREATED";
    private static final String ORGANIZATIONS_STATE_PENDING_CLOSURE = "PENDING_CLOSURE";
    private static final String VERIFICATION_STATUS_PENDING = "PENDING";
    private static final String VERIFICATION_STATUS_VERIFIED = "VERIFIED";
    private static final String VERIFICATION_STATUS_UNVERIFIED = "UNVERIFIED";
    // The user guide's lifetime for a phone verification passcode.
    private static final Duration PASSCODE_LIFETIME = Duration.ofMinutes(5);
    // The spacing the contact's PhoneNumber pattern allows, which an SMS destination does not.
    private static final Pattern PHONE_NUMBER_SPACING = Pattern.compile("[\\s()-]");

    private static final String PRIMARY_EMAIL_KEY = "primary-email";
    // The user guide: the update can be finished within 24 hours from when the code was sent.
    private static final Duration EMAIL_PASSCODE_LIFETIME = Duration.ofHours(24);
    private static final String UPDATE_PENDING = "PENDING";
    private static final String UPDATE_ACCEPTED = "ACCEPTED";
    private static final String UPDATE_PENDING_APPROVAL = "PENDING_APPROVAL";
    private static final String UPDATE_COMPLETED = "COMPLETED";
    /** The address the user guide says the passcode for a new primary email comes from. */
    private static final String PASSCODE_SENDER = "no-reply@verify.signin.aws"; // partition-literal: mail sender
    private static final String REGION_ENABLED = "ENABLED";
    private static final String REGION_DISABLED = "DISABLED";
    private static final int MAX_REGIONS_PER_PAGE = 50;
    private static final int MAX_TOKEN_LENGTH = 1000;

    private final AccountAwareStorageBackend<AlternateContact> contacts;
    private final AccountAwareStorageBackend<ContactInformation> contactInformation;
    private final AccountAwareStorageBackend<PhoneVerification> phoneVerifications;
    private final AccountAwareStorageBackend<String> accountNames;
    private final AccountAwareStorageBackend<PrimaryEmailUpdate> primaryEmailUpdates;
    private final AccountRegions accountRegions;
    private final MpaConfigurationService mpaConfigurations;
    private final AccountEventPublisher eventPublisher;
    private final RegionResolver regionResolver;
    private final OrganizationsService organizationsService;
    private final SesService sesService;
    private final SnsService snsService;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    @Inject
    public AccountService(StorageFactory storageFactory, OrganizationsService organizationsService,
                          SnsService snsService, SesService sesService, AccountRegions accountRegions,
                          MpaConfigurationService mpaConfigurations, AccountEventPublisher eventPublisher,
                          RegionResolver regionResolver, Clock clock) {
        this.contacts = storageFactory.create("account", "account-alternate-contacts.json",
                new TypeReference<Map<String, AlternateContact>>() {});
        this.contactInformation = storageFactory.create("account", "account-contact-information.json",
                new TypeReference<Map<String, ContactInformation>>() {});
        this.phoneVerifications = storageFactory.create("account", "account-phone-verifications.json",
                new TypeReference<Map<String, PhoneVerification>>() {});
        this.accountNames = storageFactory.create("account", "account-names.json",
                new TypeReference<Map<String, String>>() {});
        this.primaryEmailUpdates = storageFactory.create("account", "account-primary-email-updates.json",
                new TypeReference<Map<String, PrimaryEmailUpdate>>() {});
        this.sesService = sesService;
        this.accountRegions = accountRegions;
        this.mpaConfigurations = mpaConfigurations;
        this.eventPublisher = eventPublisher;
        this.regionResolver = regionResolver;
        this.organizationsService = organizationsService;
        this.snsService = snsService;
        this.clock = clock;
    }

    public void putAlternateContact(String callerAccountId, JsonNode request) {
        AccountRequestShapes.check("PutAlternateContact", request);
        String targetAccountId = resolveTargetAccount(callerAccountId, request);
        String type = text(request, "AlternateContactType");
        AlternateContact contact = new AlternateContact(
                type,
                text(request, "EmailAddress"),
                text(request, "Name"),
                text(request, "PhoneNumber"),
                text(request, "Title"));
        contacts.putForAccount(targetAccountId, type, contact);
    }

    public AlternateContact getAlternateContact(String callerAccountId, JsonNode request) {
        AccountRequestShapes.check("GetAlternateContact", request);
        String targetAccountId = resolveTargetAccount(callerAccountId, request);
        String type = text(request, "AlternateContactType");
        return contacts.getForAccount(targetAccountId, type)
                .orElseThrow(AccountService::notFound);
    }

    public synchronized void deleteAlternateContact(String callerAccountId, JsonNode request) {
        AccountRequestShapes.check("DeleteAlternateContact", request);
        String targetAccountId = resolveTargetAccount(callerAccountId, request);
        String type = text(request, "AlternateContactType");
        if (contacts.getForAccount(targetAccountId, type).isEmpty()) {
            throw notFound();
        }
        contacts.deleteForAccount(targetAccountId, type);
    }

    public synchronized void putContactInformation(String callerAccountId, JsonNode request) {
        AccountRequestShapes.check("PutContactInformation", request);
        String targetAccountId = resolveTargetAccount(callerAccountId, request);
        JsonNode contact = request.get("ContactInformation");
        ContactInformation information = new ContactInformation();
        information.setFullName(text(contact, "FullName"));
        information.setAddressLine1(text(contact, "AddressLine1"));
        information.setAddressLine2(text(contact, "AddressLine2"));
        information.setAddressLine3(text(contact, "AddressLine3"));
        information.setCity(text(contact, "City"));
        information.setStateOrRegion(text(contact, "StateOrRegion"));
        information.setDistrictOrCounty(text(contact, "DistrictOrCounty"));
        information.setPostalCode(text(contact, "PostalCode"));
        information.setCountryCode(text(contact, "CountryCode"));
        information.setPhoneNumber(text(contact, "PhoneNumber"));
        information.setCompanyName(text(contact, "CompanyName"));
        information.setWebsiteUrl(text(contact, "WebsiteUrl"));
        // Only the API reference states this rule, so the vendored model cannot check it.
        if (information.getStateOrRegion() == null && COUNTRIES_REQUIRING_STATE_OR_REGION
                .contains(information.getCountryCode().toUpperCase(Locale.ROOT))) {
            throw validation("StateOrRegion is required when CountryCode is "
                    + information.getCountryCode() + ".");
        }
        boolean phoneNumberChanged = contactInformation.getForAccount(targetAccountId, PRIMARY_CONTACT_KEY)
                .map(previous -> !withoutSpacing(previous.getPhoneNumber())
                        .equals(withoutSpacing(information.getPhoneNumber())))
                .orElse(true);
        contactInformation.putForAccount(targetAccountId, PRIMARY_CONTACT_KEY, information);
        // The verification status describes the number on file, so a new number is unverified. A passcode sent
        // before the change can't be used, also once the number is changed back, so it loses the number it was
        // sent to and VerifyPhoneNumber answers ConflictException until a new one is sent. Writing the same number
        // with other spacing keeps both.
        if (phoneNumberChanged) {
            phoneVerifications.getForAccount(targetAccountId, PRIMARY_CONTACT_KEY).ifPresent(verification -> {
                verification.setVerifiedPhoneNumber(null);
                verification.setPendingPhoneNumber(null);
                phoneVerifications.putForAccount(targetAccountId, PRIMARY_CONTACT_KEY, verification);
            });
        }
    }

    public PrimaryContact getContactInformation(String callerAccountId, JsonNode request) {
        AccountRequestShapes.check("GetContactInformation", request);
        String targetAccountId = resolveTargetAccount(callerAccountId, request);
        ContactInformation information = primaryContactOf(targetAccountId);
        boolean verified = phoneVerifications.getForAccount(targetAccountId, PRIMARY_CONTACT_KEY)
                .map(verification -> withoutSpacing(information.getPhoneNumber())
                        .equals(verification.getVerifiedPhoneNumber()))
                .orElse(false);
        return new PrimaryContact(information,
                verified ? VERIFICATION_STATUS_VERIFIED : VERIFICATION_STATUS_UNVERIFIED);
    }

    /**
     * Texts a six-digit passcode to the primary contact's phone number through SNS, where {@code GET /_aws/sns}
     * reads it back as the account whose contact it is. A new passcode replaces an earlier one, and expires after
     * {@link #PASSCODE_LIFETIME}.
     */
    public synchronized String sendPhoneNumberVerification(String callerAccountId, JsonNode request, String region) {
        AccountRequestShapes.check("SendPhoneNumberVerification", request);
        String targetAccountId = resolveTargetAccount(callerAccountId, request);
        String destination = withoutSpacing(primaryContactOf(targetAccountId).getPhoneNumber());
        if (!SnsService.isPublishablePhoneNumber(destination)) {
            throw validation("The phone number in the primary contact information can't receive SMS text messages.");
        }
        String passcode = String.format("%06d", random.nextInt(1_000_000));
        // SNS keeps an SMS for the account of the request scope. Sending as the contact's own account lets that
        // account read the passcode back, also when its management account asked for it.
        RequestScopes.runAs(targetAccountId, region, () -> snsService.publish(
                null, null, destination, "Your verification code is " + passcode, null, null, region));
        PhoneVerification verification = phoneVerifications.getForAccount(targetAccountId, PRIMARY_CONTACT_KEY)
                .orElseGet(PhoneVerification::new);
        verification.setPendingPasscode(passcode);
        verification.setPendingPhoneNumber(destination);
        verification.setPendingExpiresAt(clock.instant().plus(PASSCODE_LIFETIME));
        phoneVerifications.putForAccount(targetAccountId, PRIMARY_CONTACT_KEY, verification);
        return VERIFICATION_STATUS_PENDING;
    }

    /**
     * Verifies the primary contact's phone number with the passcode outstanding for it. A wrong or expired
     * passcode is used up, so the caller requests a new one, as the user guide says to. When the number changed
     * after an unexpired passcode was sent, the API reference answers {@code ConflictException}, and the passcode is
     * neither checked nor used up.
     */
    public synchronized String verifyPhoneNumber(String callerAccountId, JsonNode request) {
        AccountRequestShapes.check("VerifyPhoneNumber", request);
        String targetAccountId = resolveTargetAccount(callerAccountId, request);
        String phoneNumber = withoutSpacing(primaryContactOf(targetAccountId).getPhoneNumber());
        PhoneVerification verification = phoneVerifications.getForAccount(targetAccountId, PRIMARY_CONTACT_KEY)
                .orElse(null);
        if (verification == null || verification.getPendingPasscode() == null) {
            throw invalidPasscode();
        }
        boolean expired = !clock.instant().isBefore(verification.getPendingExpiresAt());
        if (!expired && !phoneNumber.equals(verification.getPendingPhoneNumber())) {
            throw new AwsException("ConflictException", "The primary contact phone number changed after the "
                    + "one-time passcode was sent. Request a new one for the current phone number.", 409);
        }
        boolean accepted = !expired && verification.getPendingPasscode().equals(text(request, "Otp"));
        verification.clearPending();
        if (accepted) {
            verification.setVerifiedPhoneNumber(phoneNumber);
        }
        phoneVerifications.putForAccount(targetAccountId, PRIMARY_CONTACT_KEY, verification);
        if (!accepted) {
            throw invalidPasscode();
        }
        return VERIFICATION_STATUS_VERIFIED;
    }

    /** The phone number without the spacing its pattern allows, as SMS addresses it. */
    private static String withoutSpacing(String phoneNumber) {
        return PHONE_NUMBER_SPACING.matcher(phoneNumber).replaceAll("");
    }

    private ContactInformation primaryContactOf(String accountId) {
        return contactInformation.getForAccount(accountId, PRIMARY_CONTACT_KEY)
                .orElseThrow(AccountService::contactInformationNotFound);
    }

    public AccountInformation getAccountInformation(String callerAccountId, JsonNode request) {
        AccountRequestShapes.check("GetAccountInformation", request);
        String targetAccountId = resolveTargetAccount(callerAccountId, request);
        return organizationsService.findAccount(targetAccountId)
                .map(AccountService::informationOf)
                .orElseGet(() -> new AccountInformation(targetAccountId,
                        accountNames.getForAccount(targetAccountId, ACCOUNT_NAME_KEY).orElse(null),
                        null, ACCOUNT_STATE_ACTIVE));
    }

    public void putAccountName(String callerAccountId, JsonNode request) {
        AccountRequestShapes.check("PutAccountName", request);
        String targetAccountId = resolveTargetAccount(callerAccountId, request);
        String name = text(request, "AccountName");
        // Kept for the account as well, so the name outlives its organization.
        accountNames.putForAccount(targetAccountId, ACCOUNT_NAME_KEY, name);
        organizationsService.renameAccount(targetAccountId, name);
    }

    /**
     * Keeps the Organizations name of an account created in or invited into an organization, which
     * {@code GetAccountInformation} answers once the account leaves it. A name the account already has stays.
     */
    @Override
    public void accountPlacementChanged(String managementAccountId, String accountId) {
        if (accountNames.getForAccount(accountId, ACCOUNT_NAME_KEY).isPresent()) {
            return;
        }
        organizationsService.findAccount(accountId)
                .ifPresent(account -> accountNames.putForAccount(accountId, ACCOUNT_NAME_KEY, account.getName()));
    }

    private static AccountInformation informationOf(OrganizationAccount account) {
        // An invited account existed before it joined, so its JoinedTimestamp is not its creation date.
        Instant created = JOINED_METHOD_CREATED.equals(account.getJoinedMethod())
                ? account.getJoinedTimestamp()
                : null;
        // Account Management has no PENDING_CLOSURE, which only an account closed by an earlier Floci still has.
        String organizationsState = OrganizationsService.accountState(account);
        String state = ORGANIZATIONS_STATE_PENDING_CLOSURE.equals(organizationsState)
                ? ACCOUNT_STATE_ACTIVE
                : organizationsState;
        return new AccountInformation(account.getId(), account.getName(), created, state);
    }

    public PaginatedResult<RegionStatus> listRegions(String callerAccountId, JsonNode request, String region) {
        AccountRequestShapes.check("ListRegions", request);
        String targetAccountId = resolveTargetAccount(callerAccountId, request);
        Set<String> wanted = new TreeSet<>();
        request.path("RegionOptStatusContains").forEach(status -> wanted.add(status.stringValue()));
        AwsPartition partition = partitionOf(region);
        List<RegionStatus> statuses = partition.regions().stream()
                .map(listed -> statusOf(targetAccountId, listed))
                .filter(status -> wanted.isEmpty() || wanted.contains(status.regionOptStatus()))
                .sorted(Comparator.comparing(RegionStatus::regionName))
                .toList();
        Integer maxResults = request.hasNonNull("MaxResults") ? request.get("MaxResults").intValue() : null;
        return Pagination.paginate(statuses, RegionStatus::regionName, maxResults, text(request, "NextToken"),
                MAX_REGIONS_PER_PAGE, MAX_REGIONS_PER_PAGE, MAX_TOKEN_LENGTH, "ValidationException",
                "account:ListRegions:" + targetAccountId + ":" + partition.id() + ":" + wanted);
    }

    public RegionStatus getRegionOptStatus(String callerAccountId, JsonNode request, String region) {
        AccountRequestShapes.check("GetRegionOptStatus", request);
        String targetAccountId = resolveTargetAccount(callerAccountId, request);
        return statusOf(targetAccountId, requireRegion(partitionOf(region), request));
    }

    /** Enables an opt-in Region at once, where AWS takes minutes to hours; one already enabled stays as it is. */
    public void enableRegion(String callerAccountId, JsonNode request, String region) {
        AccountRequestShapes.check("EnableRegion", request);
        changeRegion(callerAccountId, request, region, true);
    }

    /** Disables an opt-in Region at once, and keeps the resources in it, as AWS does. */
    public void disableRegion(String callerAccountId, JsonNode request, String region) {
        AccountRequestShapes.check("DisableRegion", request);
        changeRegion(callerAccountId, request, region, false);
    }

    private void changeRegion(String callerAccountId, JsonNode request, String region, boolean enable) {
        String targetAccountId = resolveTargetAccount(callerAccountId, request);
        AwsPartition partition = partitionOf(region);
        AwsPartition.Region changed = requireRegion(partition, request);
        if (!changed.optIn()) {
            throw validation("The Region " + changed.id() + " is enabled by default and can't be enabled or disabled.");
        }
        synchronized (this) {
            if (accountRegions.isEnabled(targetAccountId, changed) == enable) {
                return;
            }
            if (enable) {
                accountRegions.enable(targetAccountId, changed.id());
            } else {
                accountRegions.disable(targetAccountId, changed.id());
            }
            // The user guide: one event when the process starts, and one when it completes. Sent before another change
            // of the Region can start, so the events of two changes don't mix.
            for (String status : enable ? List.of("ENABLING", REGION_ENABLED) : List.of("DISABLING", REGION_DISABLED)) {
                eventPublisher.regionStatusChanged(callerAccountId, targetAccountId, partition.id(), changed.id(),
                        status);
            }
        }
    }

    private AwsPartition partitionOf(String region) {
        return AwsPartitions.byId(regionResolver.partitionForRegion(region));
    }

    private static AwsPartition.Region requireRegion(AwsPartition partition, JsonNode request) {
        String name = text(request, "RegionName");
        return partition.region(name)
                .orElseThrow(() -> validation("The Region " + name + " doesn't exist."));
    }

    private RegionStatus statusOf(String accountId, AwsPartition.Region region) {
        String status = !region.optIn() ? "ENABLED_BY_DEFAULT"
                : accountRegions.isEnabled(accountId, region) ? REGION_ENABLED : REGION_DISABLED;
        return new RegionStatus(region.id(), status);
    }

    public String getPrimaryEmail(String callerAccountId, JsonNode request) {
        AccountRequestShapes.check("GetPrimaryEmail", request);
        return emailAccount(callerAccountId, request).getEmail();
    }

    /**
     * Mails a six-digit passcode to the new address through SES, where {@code GET /_aws/ses} reads it back as the
     * account whose email it is. A new update replaces a pending one.
     */
    public synchronized String startPrimaryEmailUpdate(String callerAccountId, JsonNode request, String region) {
        AccountRequestShapes.check("StartPrimaryEmailUpdate", request);
        String targetAccountId = emailAccount(callerAccountId, request).getId();
        String email = text(request, "PrimaryEmail");
        if (!AccountEmails.isValid(email)) {
            throw validation("PrimaryEmail must be a valid email address.");
        }
        requireUnusedEmail(email);
        String passcode = String.format("%06d", random.nextInt(1_000_000));
        RequestScopes.runAs(targetAccountId, region, () -> sesService.sendServiceEmail(SendEmailRequest.builder()
                .source(PASSCODE_SENDER)
                .toAddresses(List.of(email))
                .region(region)
                .content(new EmailContent.Simple("Verify your new AWS account email address",
                        "Your verification code is " + passcode, null, List.of()))
                .build()));
        primaryEmailUpdates.putForAccount(targetAccountId, PRIMARY_EMAIL_KEY,
                new PrimaryEmailUpdate(email, passcode, UPDATE_PENDING, clock.instant(), null));
        return UPDATE_PENDING;
    }

    /**
     * Changes the email at once, so the update is COMPLETED by the time its status is asked for. On an account
     * multi-party approval protects it answers {@code PENDING_APPROVAL} with the approval session it started, which
     * is approved at once too.
     */
    public synchronized AcceptedPrimaryEmail acceptPrimaryEmailUpdate(String callerAccountId, JsonNode request) {
        AccountRequestShapes.check("AcceptPrimaryEmailUpdate", request);
        String targetAccountId = emailAccount(callerAccountId, request).getId();
        PrimaryEmailUpdate update = primaryEmailUpdates.getForAccount(targetAccountId, PRIMARY_EMAIL_KEY)
                .filter(pending -> UPDATE_PENDING.equals(pending.status()))
                .orElseThrow(AccountService::primaryEmailUpdateNotFound);
        if (!update.email().equals(text(request, "PrimaryEmail"))) {
            throw validation("PrimaryEmail must match the address the update was started with.");
        }
        if (!clock.instant().isBefore(update.updatedAt().plus(EMAIL_PASSCODE_LIFETIME))
                || !update.passcode().equals(text(request, "Otp"))) {
            throw validation("The one-time passcode is incorrect or has expired.");
        }
        requireUnusedEmail(update.email());
        if (!organizationsService.changeAccountEmail(targetAccountId, update.email())) {
            throw accountNotFound();
        }
        String sessionArn = mpaConfigurations.startSession(targetAccountId).orElse(null);
        primaryEmailUpdates.putForAccount(targetAccountId, PRIMARY_EMAIL_KEY,
                new PrimaryEmailUpdate(update.email(), null, UPDATE_COMPLETED, clock.instant(), sessionArn));
        return new AcceptedPrimaryEmail(sessionArn == null ? UPDATE_ACCEPTED : UPDATE_PENDING_APPROVAL, sessionArn);
    }

    public PrimaryEmailUpdate getPrimaryEmailUpdateStatus(String callerAccountId, JsonNode request) {
        AccountRequestShapes.check("GetPrimaryEmailUpdateStatus", request);
        return primaryEmailUpdates.getForAccount(resolveTargetAccount(callerAccountId, request), PRIMARY_EMAIL_KEY)
                .orElseThrow(AccountService::primaryEmailUpdateNotFound);
    }

    /** The account a primary email request acts on: the member it names, or the caller where that is supported. */
    private OrganizationAccount emailAccount(String callerAccountId, JsonNode request) {
        if (text(request, "AccountId") == null) {
            mpaConfigurations.requireProtected(callerAccountId);
        }
        return organizationsService.findAccount(resolveTargetAccount(callerAccountId, request))
                .orElseThrow(AccountService::accountNotFound);
    }

    private static AwsException accountNotFound() {
        return new AwsException("ResourceNotFoundException", "The account does not exist.", 404);
    }

    private void requireUnusedEmail(String email) {
        if (organizationsService.isAccountEmailInUse(email)) {
            throw new AwsException("ConflictException", "The email address is already in use by an AWS account.", 409);
        }
    }

    /** The GovCloud account Organizations {@code CreateGovCloudAccount} made with the standard account. */
    public GovCloudAccount getGovCloudAccountInformation(String callerAccountId, JsonNode request) {
        AccountRequestShapes.check("GetGovCloudAccountInformation", request);
        String standardAccountId = resolveTargetAccount(callerAccountId, text(request, "StandardAccountId"));
        return organizationsService.findGovCloudAccountId(standardAccountId)
                .map(govCloudAccountId -> new GovCloudAccount(govCloudAccountId, ACCOUNT_STATE_ACTIVE))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "GovCloud Account ID not found for Standard Account - " + standardAccountId + ".", 404));
    }

    private String resolveTargetAccount(String callerAccountId, JsonNode request) {
        return resolveTargetAccount(callerAccountId, text(request, "AccountId"));
    }

    private String resolveTargetAccount(String callerAccountId, String requestedAccountId) {
        if (requestedAccountId == null) {
            return callerAccountId;
        }

        Organization organization;
        OrganizationAccount caller;
        try {
            organization = organizationsService.describeOrganization(callerAccountId);
            caller = organizationsService.describeAccount(callerAccountId, callerAccountId);
            organizationsService.describeAccount(callerAccountId, requestedAccountId);
        } catch (AwsException e) {
            throw new AwsException("AccessDeniedException",
                    "The specified account cannot be accessed by the calling account.", 403);
        }

        if (!"ALL".equals(organization.getFeatureSet())) {
            throw new AwsException("AccessDeniedException",
                    "The organization must have all features enabled.", 403);
        }
        if (!organization.getEnabledServicePrincipals().containsKey(ACCOUNT_MANAGEMENT_SERVICE_PRINCIPAL)) {
            throw new AwsException("AccessDeniedException",
                    "Trusted access for AWS Account Management is not enabled for the organization.", 403);
        }

        boolean managementAccount = callerAccountId.equals(organization.getMasterAccountId());
        boolean delegatedAdministrator = caller.getDelegatedServices()
                .containsKey(ACCOUNT_MANAGEMENT_SERVICE_PRINCIPAL);
        if (!managementAccount && !delegatedAdministrator) {
            throw new AwsException("AccessDeniedException",
                    "The calling account is not the management account or a delegated administrator.", 403);
        }
        if (requestedAccountId.equals(organization.getMasterAccountId())) {
            throw new AwsException("AccessDeniedException",
                    "AccountId must name a member account, not the management account of the organization.", 403);
        }
        return requestedAccountId;
    }

    @Override
    public void clear() {
        contacts.clear();
        contactInformation.clear();
        phoneVerifications.clear();
        accountNames.clear();
        primaryEmailUpdates.clear();
    }

    /** The namespace of the resource types this service finds, as the request-resources table names it. */
    @Override
    public String namespace() {
        return "account";
    }

    /**
     * The ARN of the member account of the caller's organization a request names by its {@code AccountId}, which
     * Account Management acts on: {@code arn:aws:account::<management account>:account/<organization>/<member>}, its
     * organization and management account being ones no request gives. Empty for a caller in no organization or an
     * account its organization does not hold, which the handler refuses.
     */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        if (!"accountInOrganization".equals(type) || names.size() != 1 || names.getFirst() == null) {
            return Optional.empty();
        }
        String callerAccountId = contacts.accountId();
        Organization organization;
        try {
            organization = organizationsService.describeOrganization(callerAccountId);
            organizationsService.describeAccount(callerAccountId, names.getFirst());
        } catch (AwsException e) {
            return Optional.empty();
        }
        return Optional.of(AwsArnUtils.Arn.global(AwsArnUtils.parse(organization.getArn()).partition(), "account",
                organization.getMasterAccountId(), "account/" + organization.getId() + "/" + names.getFirst())
                .toString());
    }

    static String text(JsonNode request, String field) {
        JsonNode value = request == null ? null : request.get(field);
        return value != null && value.isString() ? value.stringValue(null) : null;
    }

    static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    private static AwsException notFound() {
        return new AwsException("ResourceNotFoundException",
                "The alternate contact does not exist for the specified account and contact type.", 404);
    }

    private static AwsException invalidPasscode() {
        return validation("The one-time passcode is incorrect or has expired. Request a new one and try again.");
    }

    private static AwsException primaryEmailUpdateNotFound() {
        return new AwsException("ResourceNotFoundException",
                "There is no primary email update for the specified account.", 404);
    }

    private static AwsException contactInformationNotFound() {
        return new AwsException("ResourceNotFoundException",
                "The contact information does not exist for the specified account.", 404);
    }
}
