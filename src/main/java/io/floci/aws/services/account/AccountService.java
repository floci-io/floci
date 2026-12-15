package io.floci.aws.services.account;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.Resettable;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.account.model.AccountInformation;
import io.floci.aws.services.account.model.AlternateContact;
import io.floci.aws.services.account.model.ContactInformation;
import io.floci.aws.services.account.model.PhoneVerification;
import io.floci.aws.services.account.model.PrimaryContact;
import io.floci.aws.services.organizations.AccountPlacementListener;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.organizations.model.Organization;
import io.floci.aws.services.organizations.model.OrganizationAccount;
import io.floci.aws.services.sns.SnsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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

    private final AccountAwareStorageBackend<AlternateContact> contacts;
    private final AccountAwareStorageBackend<ContactInformation> contactInformation;
    private final AccountAwareStorageBackend<PhoneVerification> phoneVerifications;
    private final AccountAwareStorageBackend<String> accountNames;
    private final OrganizationsService organizationsService;
    private final SnsService snsService;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    @Inject
    public AccountService(StorageFactory storageFactory, OrganizationsService organizationsService,
                          SnsService snsService, Clock clock) {
        this.contacts = storageFactory.create("account", "account-alternate-contacts.json",
                new TypeReference<Map<String, AlternateContact>>() {});
        this.contactInformation = storageFactory.create("account", "account-contact-information.json",
                new TypeReference<Map<String, ContactInformation>>() {});
        this.phoneVerifications = storageFactory.create("account", "account-phone-verifications.json",
                new TypeReference<Map<String, PhoneVerification>>() {});
        this.accountNames = storageFactory.create("account", "account-names.json",
                new TypeReference<Map<String, String>>() {});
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

    private String resolveTargetAccount(String callerAccountId, JsonNode request) {
        String requestedAccountId = text(request, "AccountId");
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

    private static String text(JsonNode request, String field) {
        JsonNode value = request == null ? null : request.get(field);
        return value != null && value.isString() ? value.stringValue(null) : null;
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    private static AwsException notFound() {
        return new AwsException("ResourceNotFoundException",
                "The alternate contact does not exist for the specified account and contact type.", 404);
    }

    private static AwsException invalidPasscode() {
        return validation("The one-time passcode is incorrect or has expired. Request a new one and try again.");
    }

    private static AwsException contactInformationNotFound() {
        return new AwsException("ResourceNotFoundException",
                "The contact information does not exist for the specified account.", 404);
    }
}
