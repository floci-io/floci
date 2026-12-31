package io.floci.aws.services.account;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.account.model.AccountInformation;
import io.floci.aws.services.account.model.AlternateContact;
import io.floci.aws.services.account.model.ContactInformation;
import io.floci.aws.services.account.model.MpaConfiguration;
import io.floci.aws.services.account.model.PhoneVerification;
import io.floci.aws.services.account.model.PrimaryEmailUpdate;
import io.floci.aws.services.account.model.RegionStatus;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.organizations.model.Organization;
import io.floci.aws.services.organizations.model.OrganizationAccount;
import io.floci.aws.services.ses.SesService;
import io.floci.aws.services.ses.model.EmailContent;
import io.floci.aws.services.ses.model.SendEmailRequest;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.services.account.AccountNameRequests.accountNameRequest;
import static io.floci.aws.services.account.AlternateContactRequests.alternateContactRequest;
import static io.floci.aws.services.account.ContactInformationRequests.contactInformationRequest;
import static io.floci.aws.services.account.ContactInformationRequests.contactOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class AccountServiceTest {
    private static final String ACCOUNT_ID = "123456789012";
    private static final String MANAGEMENT_ACCOUNT_ID = "444455556666";
    private static final String MEMBER = "111122223333";
    private static final String NEW_EMAIL = "new@example.com";
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private AccountService service;
    private OrganizationsService organizations;
    private SnsService sns;
    private SesService ses;
    private EventBridgeService eventBridge;
    private AccountRegions regions;
    private ManualClock clock;

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setUp() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        AccountAwareStorageBackend<AlternateContact> store = AccountAwareStorageBackend.inMemory(ACCOUNT_ID);
        when(storageFactory.create(eq("account"), eq("account-alternate-contacts.json"), any(TypeReference.class)))
                .thenReturn((AccountAwareStorageBackend) store);
        AccountAwareStorageBackend<ContactInformation> primaryStore = AccountAwareStorageBackend.inMemory(ACCOUNT_ID);
        when(storageFactory.create(eq("account"), eq("account-contact-information.json"), any(TypeReference.class)))
                .thenReturn((AccountAwareStorageBackend) primaryStore);
        AccountAwareStorageBackend<String> nameStore = AccountAwareStorageBackend.inMemory(ACCOUNT_ID);
        when(storageFactory.create(eq("account"), eq("account-names.json"), any(TypeReference.class)))
                .thenReturn((AccountAwareStorageBackend) nameStore);
        AccountAwareStorageBackend<PhoneVerification> verificationStore =
                AccountAwareStorageBackend.inMemory(ACCOUNT_ID);
        when(storageFactory.create(eq("account"), eq("account-phone-verifications.json"), any(TypeReference.class)))
                .thenReturn((AccountAwareStorageBackend) verificationStore);
        AccountAwareStorageBackend<PrimaryEmailUpdate> emailStore = AccountAwareStorageBackend.inMemory(ACCOUNT_ID);
        when(storageFactory.create(eq("account"), eq("account-primary-email-updates.json"), any(TypeReference.class)))
                .thenReturn((AccountAwareStorageBackend) emailStore);
        AccountAwareStorageBackend<Boolean> regionStore = AccountAwareStorageBackend.inMemory(ACCOUNT_ID);
        when(storageFactory.create(eq("account"), eq("account-regions.json"), any(TypeReference.class)))
                .thenReturn((AccountAwareStorageBackend) regionStore);
        AccountAwareStorageBackend<MpaConfiguration> mpaStore = AccountAwareStorageBackend.inMemory(ACCOUNT_ID);
        when(storageFactory.create(eq("account"), eq("account-mpa-configurations.json"), any(TypeReference.class)))
                .thenReturn((AccountAwareStorageBackend) mpaStore);
        organizations = mock(OrganizationsService.class);
        sns = mock(SnsService.class);
        clock = new ManualClock(Instant.parse("2026-12-01T12:00:00Z"));
        ses = mock(SesService.class);
        eventBridge = mock(EventBridgeService.class);
        regions = new AccountRegions(storageFactory);
        service = new AccountService(storageFactory, organizations, sns, ses, regions,
                new MpaConfigurationService(storageFactory, organizations, clock),
                new AccountEventPublisher(eventBridge, mapper), new RegionResolver("us-east-1", ACCOUNT_ID), clock);
    }

    @Test
    void anOptInRegionIsEnabledAndDisabled() {
        ObjectNode request = mapper.createObjectNode().put("RegionName", "ap-east-1");
        assertEquals("DISABLED", service.getRegionOptStatus(ACCOUNT_ID, request, "us-east-1").regionOptStatus());

        service.enableRegion(ACCOUNT_ID, request, "us-east-1");
        service.enableRegion(ACCOUNT_ID, request, "us-east-1");
        assertEquals("ENABLED", service.getRegionOptStatus(ACCOUNT_ID, request, "us-east-1").regionOptStatus());
        assertEquals("DISABLED", service.getRegionOptStatus("210987654321", request, "us-east-1").regionOptStatus());

        service.disableRegion(ACCOUNT_ID, request, "us-east-1");
        assertEquals("DISABLED", service.getRegionOptStatus(ACCOUNT_ID, request, "us-east-1").regionOptStatus());

        InOrder inOrder = inOrder(eventBridge);
        for (String status : List.of("ENABLING", "ENABLED", "DISABLING", "DISABLED")) {
            inOrder.verify(eventBridge).publishServiceEvent("aws.account", "Region Opt-In Status Change",
                    "{\"accountId\":\"" + ACCOUNT_ID + "\",\"regionName\":\"ap-east-1\",\"status\":\"" + status + "\"}",
                    "arn:aws:account::" + ACCOUNT_ID + ":account", "us-east-1");
        }
        verifyNoMoreInteractions(eventBridge);
    }

    @Test
    void aDefaultOrUnknownRegionIsNotChanged() {
        for (String region : List.of("us-west-2", "xx-nowhere-1", "cn-north-1")) {
            ObjectNode request = mapper.createObjectNode().put("RegionName", region);
            for (Executable change : List.<Executable>of(
                    () -> service.enableRegion(ACCOUNT_ID, request, "us-east-1"),
                    () -> service.disableRegion(ACCOUNT_ID, request, "us-east-1"))) {
                assertEquals("ValidationException", assertThrows(AwsException.class, change).getErrorCode());
            }
        }
        assertEquals("ENABLED_BY_DEFAULT", service.getRegionOptStatus(ACCOUNT_ID,
                mapper.createObjectNode().put("RegionName", "us-west-2"), "us-east-1").regionOptStatus());
    }

    @Test
    void regionsAreListedByStatusAndPage() {
        service.enableRegion(ACCOUNT_ID, mapper.createObjectNode().put("RegionName", "ap-east-1"), "us-east-1");
        ObjectNode enabled = mapper.createObjectNode();
        enabled.putArray("RegionOptStatusContains").add("ENABLED");
        assertEquals(List.of(new RegionStatus("ap-east-1", "ENABLED")),
                service.listRegions(ACCOUNT_ID, enabled, "us-east-1").items());

        ObjectNode page = mapper.createObjectNode().put("MaxResults", 50);
        List<RegionStatus> all = service.listRegions(ACCOUNT_ID, page, "us-east-1").items();
        List<RegionStatus> paged = new ArrayList<>();
        page.put("MaxResults", 10);
        String token;
        do {
            PaginatedResult<RegionStatus> result = service.listRegions(ACCOUNT_ID, page, "us-east-1");
            paged.addAll(result.items());
            token = result.nextToken();
            page.put("NextToken", token);
        } while (token != null);
        assertEquals(all, paged);
        page.put("MaxResults", 1);
        page.remove("NextToken");
        String unfiltered = service.listRegions(ACCOUNT_ID, page, "us-east-1").nextToken();
        ObjectNode filtered = mapper.createObjectNode().put("NextToken", unfiltered);
        filtered.putArray("RegionOptStatusContains").add("DISABLED");
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> service.listRegions(ACCOUNT_ID, filtered, "us-east-1")).getErrorCode());
        page.put("NextToken", "not-a-token");
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> service.listRegions(ACCOUNT_ID, page, "us-east-1")).getErrorCode());
    }

    @Test
    void aPrimaryEmailPasscodeIsAcceptedForADay() {
        when(organizations.changeAccountEmail(MEMBER, NEW_EMAIL)).thenReturn(true);
        String passcode = startPrimaryEmailUpdate();
        clock.advance(Duration.ofHours(24).minusSeconds(1));

        assertEquals("ACCEPTED", service.acceptPrimaryEmailUpdate(ACCOUNT_ID, primaryEmail().put("Otp", passcode))
                .status());
    }

    @Test
    void aPrimaryEmailPasscodeIsRefusedAfterADay() {
        String passcode = startPrimaryEmailUpdate();
        clock.advance(Duration.ofHours(24));

        assertEquals("ValidationException", assertThrows(AwsException.class, () -> service.acceptPrimaryEmailUpdate(
                ACCOUNT_ID, primaryEmail().put("Otp", passcode))).getErrorCode());
        verify(organizations, never()).changeAccountEmail(any(), any());
    }

    @Test
    void aPrimaryEmailUpdateIsNotCompletedForAnAccountThatLeftItsOrganization() {
        String passcode = startPrimaryEmailUpdate();
        when(organizations.changeAccountEmail(MEMBER, NEW_EMAIL)).thenReturn(false);

        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.acceptPrimaryEmailUpdate(ACCOUNT_ID, primaryEmail().put("Otp", passcode))).getErrorCode());
        assertEquals("PENDING", service.getPrimaryEmailUpdateStatus(ACCOUNT_ID,
                mapper.createObjectNode().put("AccountId", MEMBER)).status());
    }

    private String startPrimaryEmailUpdate() {
        callerIsInAnOrganizationManagedBy(ACCOUNT_ID, new OrganizationAccount());
        OrganizationAccount member = new OrganizationAccount();
        member.setId(MEMBER);
        when(organizations.findAccount(MEMBER)).thenReturn(Optional.of(member));
        service.startPrimaryEmailUpdate(ACCOUNT_ID, primaryEmail(), "us-east-1");
        ArgumentCaptor<SendEmailRequest> mail = ArgumentCaptor.forClass(SendEmailRequest.class);
        verify(ses).sendServiceEmail(mail.capture());
        return passcodeOf(((EmailContent.Simple) mail.getValue().content()).bodyText());
    }

    private ObjectNode primaryEmail() {
        return mapper.createObjectNode().put("AccountId", MEMBER).put("PrimaryEmail", NEW_EMAIL);
    }

    @Test
    void ownAccountPutAndGetRoundTrip() {
        ObjectNode request = alternateContactRequest();
        service.putAlternateContact(ACCOUNT_ID, request);
        AlternateContact contact = service.getAlternateContact(ACCOUNT_ID, request);
        assertEquals("security@example.com", contact.getEmailAddress());
        assertEquals("SECURITY", contact.getAlternateContactType());
    }

    @Test
    void nonStringAccountIdReturnsSerializationException() {
        ObjectNode request = alternateContactRequest();
        request.put("AccountId", 123456789012L);
        AwsException error = assertThrows(AwsException.class,
                () -> service.putAlternateContact(ACCOUNT_ID, request));
        assertEquals("SerializationException", error.getErrorCode());
        assertEquals("AccountId must be a string.", error.getMessage());
    }

    @Test
    void clearRemovesContacts() {
        ObjectNode request = alternateContactRequest();
        service.putAlternateContact(ACCOUNT_ID, request);
        service.clear();
        AwsException error = assertThrows(AwsException.class,
                () -> service.getAlternateContact(ACCOUNT_ID, request));
        assertEquals("ResourceNotFoundException", error.getErrorCode());
    }

    @Test
    void deleteRemovesContactAndDeletingUnsetThrows() {
        ObjectNode request = alternateContactRequest();
        service.putAlternateContact(ACCOUNT_ID, request);
        service.deleteAlternateContact(ACCOUNT_ID, request);
        AwsException getError = assertThrows(AwsException.class,
                () -> service.getAlternateContact(ACCOUNT_ID, request));
        assertEquals("ResourceNotFoundException", getError.getErrorCode());
        AwsException deleteError = assertThrows(AwsException.class,
                () -> service.deleteAlternateContact(ACCOUNT_ID, request));
        assertEquals("ResourceNotFoundException", deleteError.getErrorCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"AlternateContactType", "Name", "Title", "EmailAddress", "PhoneNumber"})
    void putAlternateContactRejectsAMissingRequiredMember(String member) {
        ObjectNode request = alternateContactRequest();
        request.remove(member);
        assertInvalidParameter(() -> service.putAlternateContact(ACCOUNT_ID, request), member);
    }

    @ParameterizedTest
    @ValueSource(strings = {"BILLING", "OPERATIONS", "SECURITY"})
    void putAlternateContactAcceptsEachContactType(String type) {
        ObjectNode request = alternateContactRequest();
        request.put("AlternateContactType", type);
        service.putAlternateContact(ACCOUNT_ID, request);

        assertEquals(type, service.getAlternateContact(ACCOUNT_ID, request).getAlternateContactType());
    }

    @Test
    void putAlternateContactAcceptsAPhoneNumberWithoutAPlus() {
        ObjectNode request = alternateContactRequest();
        request.put("PhoneNumber", "12025550123");
        service.putAlternateContact(ACCOUNT_ID, request);

        assertEquals("12025550123", service.getAlternateContact(ACCOUNT_ID, request).getPhoneNumber());
    }

    @ParameterizedTest
    @CsvSource({"Name,64", "Title,50", "PhoneNumber,25"})
    void putAlternateContactEnforcesTheMaximumLengthOfEachMember(String member, int maximum) {
        ObjectNode request = alternateContactRequest();
        request.put(member, "1".repeat(maximum));
        service.putAlternateContact(ACCOUNT_ID, request);

        request.put(member, "1".repeat(maximum + 1));
        assertInvalidParameter(() -> service.putAlternateContact(ACCOUNT_ID, request), member);
    }

    @Test
    void putAlternateContactLimitsTheEmailAddressTo254Characters() {
        ObjectNode request = alternateContactRequest();
        request.put("EmailAddress", "a".repeat(242) + "@example.com");
        service.putAlternateContact(ACCOUNT_ID, request);

        request.put("EmailAddress", "a".repeat(243) + "@example.com");
        assertInvalidParameter(() -> service.putAlternateContact(ACCOUNT_ID, request), "EmailAddress");
    }

    @ParameterizedTest
    @CsvSource({"EmailAddress,security.example.com", "EmailAddress,security@example", "PhoneNumber,555-CALL",
            "Name,''"})
    void putAlternateContactRejectsAMemberOutsideItsConstraints(String member, String value) {
        ObjectNode request = alternateContactRequest();
        request.put(member, value);
        assertInvalidParameter(() -> service.putAlternateContact(ACCOUNT_ID, request), member);
    }

    @Test
    void putAlternateContactWithANonStringMemberThrowsSerialization() {
        ObjectNode request = alternateContactRequest();
        request.put("PhoneNumber", 15550100);
        AwsException error = assertThrows(AwsException.class,
                () -> service.putAlternateContact(ACCOUNT_ID, request));
        assertEquals("SerializationException", error.getErrorCode());
        assertEquals("PhoneNumber must be a string.", error.getMessage());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"OTHER", "security"})
    void getAndDeleteAlternateContactRequireAKnownContactType(String type) {
        ObjectNode request = mapper.createObjectNode().put("AlternateContactType", type);

        assertInvalidParameter(() -> service.getAlternateContact(ACCOUNT_ID, request), "AlternateContactType");
        assertInvalidParameter(() -> service.deleteAlternateContact(ACCOUNT_ID, request),
                "AlternateContactType");
    }

    @Test
    void alternateContactChecksTheRequestBeforeTheTargetAccount() {
        when(organizations.describeOrganization(ACCOUNT_ID))
                .thenThrow(new AwsException("AWSOrganizationsNotInUseException", "no organization", 400));
        ObjectNode request = mapper.createObjectNode();
        request.put("AccountId", "111122223333");
        request.put("AlternateContactType", "OTHER");

        assertInvalidParameter(() -> service.getAlternateContact(ACCOUNT_ID, request), "AlternateContactType");
    }

    @Test
    void alternateContactRejectsAMalformedAccountId() {
        ObjectNode request = alternateContactRequest();
        request.put("AccountId", "1234");

        assertInvalidParameter(() -> service.putAlternateContact(ACCOUNT_ID, request), "AccountId");
        assertInvalidParameter(() -> service.getAlternateContact(ACCOUNT_ID, request), "AccountId");
        assertInvalidParameter(() -> service.deleteAlternateContact(ACCOUNT_ID, request), "AccountId");
    }

    @Test
    void findsTheMemberAccountOfTheCallersOrganizationARequestNames() {
        Organization organization = new Organization();
        organization.setId("o-abcdefghij");
        organization.setArn("arn:aws:organizations::" + ACCOUNT_ID + ":organization/o-abcdefghij");
        organization.setMasterAccountId(ACCOUNT_ID);
        when(organizations.describeOrganization(ACCOUNT_ID)).thenReturn(organization);
        when(organizations.describeAccount(ACCOUNT_ID, "999988887777"))
                .thenThrow(new AwsException("AccountNotFoundException", "not a member", 400));

        assertEquals(Optional.of("arn:aws:account::" + ACCOUNT_ID + ":account/o-abcdefghij/111122223333"),
                service.find("accountInOrganization", List.of("111122223333"), "us-east-1"));
        // An account the organization does not hold, and another type, find nothing.
        assertEquals(Optional.empty(), service.find("accountInOrganization", List.of("999988887777"), "us-east-1"));
        assertEquals(Optional.empty(), service.find("account", List.of("111122223333"), "us-east-1"));
    }

    @Test
    void findsNoMemberAccountForACallerInNoOrganization() {
        when(organizations.describeOrganization(ACCOUNT_ID))
                .thenThrow(new AwsException("AWSOrganizationsNotInUseException", "no organization", 400));
        assertEquals(Optional.empty(), service.find("accountInOrganization", List.of("111122223333"), "us-east-1"));
    }

    @Test
    void contactInformationPutAndGetRoundTrip() {
        ObjectNode request = contactInformationRequest();
        ObjectNode contact = contactOf(request);
        contact.put("AddressLine2", "Suite 500");
        contact.put("CompanyName", "Example Corp");
        contact.put("WebsiteUrl", "https://example.com");

        service.putContactInformation(ACCOUNT_ID, request);
        ContactInformation stored =
                service.getContactInformation(ACCOUNT_ID, mapper.createObjectNode()).contactInformation();

        assertEquals("Jane Doe", stored.getFullName());
        assertEquals("1 Main St", stored.getAddressLine1());
        assertEquals("Suite 500", stored.getAddressLine2());
        assertNull(stored.getAddressLine3());
        assertEquals("Seattle", stored.getCity());
        assertEquals("WA", stored.getStateOrRegion());
        assertNull(stored.getDistrictOrCounty());
        assertEquals("98101", stored.getPostalCode());
        assertEquals("US", stored.getCountryCode());
        assertEquals("+12065550100", stored.getPhoneNumber());
        assertEquals("Example Corp", stored.getCompanyName());
        assertEquals("https://example.com", stored.getWebsiteUrl());
    }

    @Test
    void putContactInformationReplacesThePreviousContact() {
        ObjectNode first = contactInformationRequest();
        contactOf(first).put("CompanyName", "Example Corp");
        service.putContactInformation(ACCOUNT_ID, first);

        ObjectNode second = contactInformationRequest();
        contactOf(second).put("FullName", "John Roe");
        service.putContactInformation(ACCOUNT_ID, second);

        ContactInformation stored =
                service.getContactInformation(ACCOUNT_ID, mapper.createObjectNode()).contactInformation();
        assertEquals("John Roe", stored.getFullName());
        assertNull(stored.getCompanyName());
    }

    @Test
    void getContactInformationBeforePutThrowsResourceNotFound() {
        AwsException error = assertThrows(AwsException.class,
                () -> service.getContactInformation(ACCOUNT_ID, mapper.createObjectNode()));
        assertEquals("ResourceNotFoundException", error.getErrorCode());
        assertEquals(404, error.getHttpStatus());
    }

    @Test
    void putContactInformationWithoutContactInformationThrowsValidation() {
        AwsException error = assertThrows(AwsException.class,
                () -> service.putContactInformation(ACCOUNT_ID, mapper.createObjectNode()));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void putContactInformationWithNonStructureContactInformationThrowsSerialization() {
        ObjectNode request = mapper.createObjectNode();
        request.put("ContactInformation", "Jane Doe");
        AwsException error = assertThrows(AwsException.class,
                () -> service.putContactInformation(ACCOUNT_ID, request));
        assertEquals("SerializationException", error.getErrorCode());
    }

    @Test
    void putContactInformationWithANonStringMemberThrowsSerialization() {
        ObjectNode request = contactInformationRequest();
        contactOf(request).put("PostalCode", 98101);
        AwsException error = assertThrows(AwsException.class,
                () -> service.putContactInformation(ACCOUNT_ID, request));
        assertEquals("SerializationException", error.getErrorCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"FullName", "AddressLine1", "City", "PostalCode", "CountryCode", "PhoneNumber"})
    void putContactInformationRejectsAMissingRequiredMember(String member) {
        ObjectNode request = contactInformationRequest();
        contactOf(request).remove(member);
        AwsException error = assertThrows(AwsException.class,
                () -> service.putContactInformation(ACCOUNT_ID, request));
        assertEquals("ValidationException", error.getErrorCode());
        assertTrue(error.getMessage().contains(member), error.getMessage());
    }

    @ParameterizedTest
    @CsvSource({"FullName,50", "AddressLine1,60", "AddressLine2,60", "AddressLine3,60", "City,50",
            "StateOrRegion,50", "DistrictOrCounty,50", "PostalCode,20", "CompanyName,50", "WebsiteUrl,256"})
    void putContactInformationEnforcesTheMaximumLengthOfEachMember(String member, int maximum) {
        ObjectNode request = contactInformationRequest();
        contactOf(request).put(member, "1".repeat(maximum));
        service.putContactInformation(ACCOUNT_ID, request);

        assertContactInformationRejected(member, "1".repeat(maximum + 1));
    }

    @Test
    void putContactInformationRejectsAnEmptyOptionalMember() {
        assertContactInformationRejected("AddressLine2", "");
    }

    @ParameterizedTest
    @ValueSource(strings = {"U", "USA"})
    void putContactInformationRequiresATwoCharacterCountryCode(String countryCode) {
        assertContactInformationRejected("CountryCode", countryCode);
    }

    @Test
    void putContactInformationAcceptsSpacesParenthesesAndHyphensInThePhoneNumber() {
        ObjectNode request = contactInformationRequest();
        contactOf(request).put("PhoneNumber", "+1 (206) 555-0100");

        service.putContactInformation(ACCOUNT_ID, request);

        assertEquals("+1 (206) 555-0100",
                service.getContactInformation(ACCOUNT_ID, mapper.createObjectNode()).contactInformation().getPhoneNumber());
    }

    @ParameterizedTest
    @ValueSource(strings = {"12065550100", "+", "1+2065550100", "+1 206 555 ext 7"})
    void putContactInformationRejectsAPhoneNumberOutsideThePattern(String phoneNumber) {
        assertContactInformationRejected("PhoneNumber", phoneNumber);
    }

    @Test
    void putContactInformationLimitsThePhoneNumberToTwentyCharacters() {
        ObjectNode request = contactInformationRequest();
        contactOf(request).put("PhoneNumber", "+" + "1".repeat(19));
        service.putContactInformation(ACCOUNT_ID, request);

        assertContactInformationRejected("PhoneNumber", "+" + "1".repeat(20));
    }

    @ParameterizedTest
    @ValueSource(strings = {"US", "CA", "GB", "DE", "JP", "IN", "BR"})
    void putContactInformationRequiresStateOrRegionForTheDocumentedCountries(String countryCode) {
        ObjectNode request = contactInformationRequest();
        ObjectNode contact = contactOf(request);
        contact.put("CountryCode", countryCode);
        contact.remove("StateOrRegion");
        AwsException error = assertThrows(AwsException.class,
                () -> service.putContactInformation(ACCOUNT_ID, request));
        assertEquals("ValidationException", error.getErrorCode());
        assertTrue(error.getMessage().contains("StateOrRegion"), error.getMessage());
    }

    @Test
    void putContactInformationRequiresStateOrRegionForALowercaseCountryCode() {
        ObjectNode request = contactInformationRequest();
        ObjectNode contact = contactOf(request);
        contact.put("CountryCode", "us");
        contact.remove("StateOrRegion");
        AwsException error = assertThrows(AwsException.class,
                () -> service.putContactInformation(ACCOUNT_ID, request));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void putContactInformationAllowsNoStateOrRegionElsewhere() {
        ObjectNode request = contactInformationRequest();
        ObjectNode contact = contactOf(request);
        contact.put("CountryCode", "FR");
        contact.remove("StateOrRegion");

        service.putContactInformation(ACCOUNT_ID, request);

        assertNull(service.getContactInformation(ACCOUNT_ID, mapper.createObjectNode()).contactInformation()
                .getStateOrRegion());
    }

    @Test
    void contactInformationForAnotherAccountNeedsAnOrganization() {
        when(organizations.describeOrganization(ACCOUNT_ID))
                .thenThrow(new AwsException("AWSOrganizationsNotInUseException", "no organization", 400));
        ObjectNode request = contactInformationRequest();
        request.put("AccountId", "111122223333");

        AwsException putError = assertThrows(AwsException.class,
                () -> service.putContactInformation(ACCOUNT_ID, request));
        assertEquals("AccessDeniedException", putError.getErrorCode());
        AwsException getError = assertThrows(AwsException.class,
                () -> service.getContactInformation(ACCOUNT_ID, request));
        assertEquals("AccessDeniedException", getError.getErrorCode());
    }

    @Test
    void contactInformationRejectsAMalformedAccountId() {
        ObjectNode request = contactInformationRequest();
        request.put("AccountId", "1234");

        AwsException putError = assertThrows(AwsException.class,
                () -> service.putContactInformation(ACCOUNT_ID, request));
        assertEquals("ValidationException", putError.getErrorCode());
        AwsException getError = assertThrows(AwsException.class,
                () -> service.getContactInformation(ACCOUNT_ID, request));
        assertEquals("ValidationException", getError.getErrorCode());
    }

    @Test
    void managementAccountPutsContactInformationForAMemberAccount() {
        String member = "111122223333";
        callerIsInAnOrganizationManagedBy(ACCOUNT_ID, new OrganizationAccount());
        ObjectNode request = contactInformationRequest();
        request.put("AccountId", member);

        service.putContactInformation(ACCOUNT_ID, request);

        ObjectNode memberRequest = mapper.createObjectNode();
        memberRequest.put("AccountId", member);
        assertEquals("Jane Doe",
                service.getContactInformation(ACCOUNT_ID, memberRequest).contactInformation().getFullName());
        assertEquals("Jane Doe",
                service.getContactInformation(member, mapper.createObjectNode()).contactInformation().getFullName());
        AwsException error = assertThrows(AwsException.class,
                () -> service.getContactInformation(ACCOUNT_ID, mapper.createObjectNode()));
        assertEquals("ResourceNotFoundException", error.getErrorCode());
    }

    @Test
    void delegatedAdministratorCannotNameTheManagementAccount() {
        callerIsInAnOrganizationManagedBy(MANAGEMENT_ACCOUNT_ID, delegatedAdministrator());
        ObjectNode alternateContact = alternateContactRequest();
        alternateContact.put("AccountId", MANAGEMENT_ACCOUNT_ID);
        ObjectNode contactInformation = contactInformationRequest();
        contactInformation.put("AccountId", MANAGEMENT_ACCOUNT_ID);

        assertManagementAccountRefused(() -> service.putAlternateContact(ACCOUNT_ID, alternateContact));
        assertManagementAccountRefused(() -> service.getAlternateContact(ACCOUNT_ID, alternateContact));
        assertManagementAccountRefused(() -> service.deleteAlternateContact(ACCOUNT_ID, alternateContact));
        assertManagementAccountRefused(() -> service.putContactInformation(ACCOUNT_ID, contactInformation));
        assertManagementAccountRefused(() -> service.getContactInformation(ACCOUNT_ID, contactInformation));
        assertManagementAccountRefused(() -> service.putAccountName(ACCOUNT_ID,
                accountNameRequest(MANAGEMENT_ACCOUNT_ID, "Management")));
        assertManagementAccountRefused(() -> service.getAccountInformation(ACCOUNT_ID,
                mapper.createObjectNode().put("AccountId", MANAGEMENT_ACCOUNT_ID)));
    }

    @Test
    void managementAccountCannotNameItself() {
        callerIsInAnOrganizationManagedBy(ACCOUNT_ID, new OrganizationAccount());
        ObjectNode request = alternateContactRequest();
        request.put("AccountId", ACCOUNT_ID);

        assertManagementAccountRefused(() -> service.putAlternateContact(ACCOUNT_ID, request));
    }

    @Test
    void delegatedAdministratorCanNameItsOwnAccount() {
        callerIsInAnOrganizationManagedBy(MANAGEMENT_ACCOUNT_ID, delegatedAdministrator());
        ObjectNode request = alternateContactRequest();
        request.put("AccountId", ACCOUNT_ID);

        service.putAlternateContact(ACCOUNT_ID, request);

        assertEquals("security@example.com",
                service.getAlternateContact(ACCOUNT_ID, alternateContactRequest()).getEmailAddress());
    }

    @Test
    void clearRemovesContactInformation() {
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());
        service.clear();
        AwsException error = assertThrows(AwsException.class,
                () -> service.getContactInformation(ACCOUNT_ID, mapper.createObjectNode()));
        assertEquals("ResourceNotFoundException", error.getErrorCode());
    }

    @Test
    void accountOutsideAnOrganizationIsActiveAndUnnamedUntilPutAccountName() {
        assertEquals(new AccountInformation(ACCOUNT_ID, null, null, "ACTIVE"),
                service.getAccountInformation(ACCOUNT_ID, mapper.createObjectNode()));

        service.putAccountName(ACCOUNT_ID, accountNameRequest("Dev Sandbox"));
        service.putAccountName(ACCOUNT_ID, accountNameRequest("Dev Sandbox 2"));

        assertEquals(new AccountInformation(ACCOUNT_ID, "Dev Sandbox 2", null, "ACTIVE"),
                service.getAccountInformation(ACCOUNT_ID, mapper.createObjectNode()));
        assertNull(service.getAccountInformation("111122223333", mapper.createObjectNode()).accountName());
    }

    @Test
    void accountInAnOrganizationIsDescribedByItsOrganizationRecord() {
        Instant joined = Instant.parse("2026-11-17T08:00:00Z");
        when(organizations.findAccount(ACCOUNT_ID))
                .thenReturn(Optional.of(organizationAccount("CREATED", "ACTIVE", joined)));

        assertEquals(new AccountInformation(ACCOUNT_ID, "Team Account", joined, "ACTIVE"),
                service.getAccountInformation(ACCOUNT_ID, mapper.createObjectNode()));
    }

    @Test
    void invitedAccountHasNoCreationDate() {
        when(organizations.findAccount(ACCOUNT_ID))
                .thenReturn(Optional.of(organizationAccount("INVITED", "ACTIVE", Instant.EPOCH)));

        assertNull(service.getAccountInformation(ACCOUNT_ID, mapper.createObjectNode()).accountCreatedDate());
    }

    @Test
    void accountPendingClosureIsStillActive() {
        when(organizations.findAccount(ACCOUNT_ID))
                .thenReturn(Optional.of(organizationAccount("CREATED", "PENDING_CLOSURE", Instant.EPOCH)));

        assertEquals("ACTIVE", service.getAccountInformation(ACCOUNT_ID, mapper.createObjectNode()).accountState());
    }

    @Test
    void closedAccountReportsClosedRatherThanItsSuspendedStatus() {
        when(organizations.findAccount(ACCOUNT_ID))
                .thenReturn(Optional.of(organizationAccount("CREATED", "SUSPENDED", Instant.EPOCH)));

        assertEquals("CLOSED", service.getAccountInformation(ACCOUNT_ID, mapper.createObjectNode()).accountState());
    }

    @Test
    void putAccountNameRenamesTheOrganizationRecordAndKeepsTheNameForTheAccount() {
        service.putAccountName(ACCOUNT_ID, accountNameRequest("Team Account"));

        verify(organizations).renameAccount(ACCOUNT_ID, "Team Account");
        // Once no organization holds the account, the name kept for it answers.
        assertEquals("Team Account",
                service.getAccountInformation(ACCOUNT_ID, mapper.createObjectNode()).accountName());
    }

    @Test
    void managementAccountRenamesAMemberAccount() {
        String member = "111122223333";
        callerIsInAnOrganizationManagedBy(ACCOUNT_ID, new OrganizationAccount());

        service.putAccountName(ACCOUNT_ID, accountNameRequest(member, "Member"));

        verify(organizations).renameAccount(member, "Member");
    }

    @Test
    void accountInformationForAnotherAccountNeedsAnOrganization() {
        when(organizations.describeOrganization(ACCOUNT_ID))
                .thenThrow(new AwsException("AWSOrganizationsNotInUseException", "no organization", 400));

        AwsException putError = assertThrows(AwsException.class,
                () -> service.putAccountName(ACCOUNT_ID, accountNameRequest("111122223333", "Member")));
        assertEquals("AccessDeniedException", putError.getErrorCode());
        AwsException getError = assertThrows(AwsException.class, () -> service.getAccountInformation(ACCOUNT_ID,
                mapper.createObjectNode().put("AccountId", "111122223333")));
        assertEquals("AccessDeniedException", getError.getErrorCode());
    }

    @Test
    void accountInformationRejectsAMalformedAccountId() {
        assertInvalidParameter(() -> service.putAccountName(ACCOUNT_ID, accountNameRequest("1234", "Member")),
                "AccountId");
        assertInvalidParameter(() -> service.getAccountInformation(ACCOUNT_ID,
                mapper.createObjectNode().put("AccountId", "1234")), "AccountId");
    }

    @ParameterizedTest
    @ValueSource(strings = {"A", "Dev Sandbox", "a!\"#$%&'()*+,-./0:;=?@[\\]^_`{|}~"})
    void putAccountNameAcceptsPrintableAsciiOtherThanAngleBrackets(String name) {
        service.putAccountName(ACCOUNT_ID, accountNameRequest(name));

        assertEquals(name, service.getAccountInformation(ACCOUNT_ID, mapper.createObjectNode()).accountName());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "<script>", "a>b", "Caf\u00e9", "tab\there"})
    void putAccountNameRejectsANameOutsideTheModel(String name) {
        assertInvalidParameter(() -> service.putAccountName(ACCOUNT_ID, accountNameRequest(name)), "AccountName");
    }

    @Test
    void putAccountNameLimitsTheNameToFiftyCharacters() {
        service.putAccountName(ACCOUNT_ID, accountNameRequest("a".repeat(50)));

        assertInvalidParameter(() -> service.putAccountName(ACCOUNT_ID, accountNameRequest("a".repeat(51))),
                "AccountName");
    }

    @Test
    void putAccountNameRequiresAName() {
        assertInvalidParameter(() -> service.putAccountName(ACCOUNT_ID, mapper.createObjectNode()),
                "AccountName");
    }

    @Test
    void putAccountNameWithANonStringNameThrowsSerialization() {
        ObjectNode request = mapper.createObjectNode();
        request.put("AccountName", 42);

        AwsException error = assertThrows(AwsException.class, () -> service.putAccountName(ACCOUNT_ID, request));
        assertEquals("SerializationException", error.getErrorCode());
        assertEquals("AccountName must be a string.", error.getMessage());
    }

    @Test
    void clearRemovesAccountNames() {
        service.putAccountName(ACCOUNT_ID, accountNameRequest("Dev Sandbox"));
        service.clear();

        assertNull(service.getAccountInformation(ACCOUNT_ID, mapper.createObjectNode()).accountName());
    }

    @Test
    void accountKeepsItsOrganizationNameOnceItLeaves() {
        when(organizations.findAccount(ACCOUNT_ID))
                .thenReturn(Optional.of(organizationAccount("CREATED", "ACTIVE", Instant.EPOCH)));

        service.accountPlacementChanged(MANAGEMENT_ACCOUNT_ID, ACCOUNT_ID);
        when(organizations.findAccount(ACCOUNT_ID)).thenReturn(Optional.empty());

        assertEquals("Team Account",
                service.getAccountInformation(ACCOUNT_ID, mapper.createObjectNode()).accountName());
    }

    @Test
    void joiningAnOrganizationKeepsTheNameTheAccountAlreadyHas() {
        service.putAccountName(ACCOUNT_ID, accountNameRequest("Own Name"));
        when(organizations.findAccount(ACCOUNT_ID))
                .thenReturn(Optional.of(organizationAccount("INVITED", "ACTIVE", Instant.EPOCH)));

        service.accountPlacementChanged(MANAGEMENT_ACCOUNT_ID, ACCOUNT_ID);
        when(organizations.findAccount(ACCOUNT_ID)).thenReturn(Optional.empty());

        assertEquals("Own Name",
                service.getAccountInformation(ACCOUNT_ID, mapper.createObjectNode()).accountName());
    }

    @Test
    void newContactInformationIsUnverified() {
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());

        assertEquals("UNVERIFIED", verificationStatus());
    }

    @Test
    void sendPhoneNumberVerificationTextsAPasscodeThatVerifyPhoneNumberAccepts() {
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());

        assertEquals("PENDING",
                service.sendPhoneNumberVerification(ACCOUNT_ID, mapper.createObjectNode(), "eu-west-1"));
        String message = lastSms("+12065550100", "eu-west-1");
        assertTrue(message.matches("Your verification code is [0-9]{6}"), message);
        assertEquals("UNVERIFIED", verificationStatus());

        assertEquals("VERIFIED", service.verifyPhoneNumber(ACCOUNT_ID, otp(passcodeOf(message))));
        assertEquals("VERIFIED", verificationStatus());
    }

    @Test
    void verifyPhoneNumberAcceptsThePasscodeUntilItExpires() {
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());
        String passcode = sendPasscode();

        clock.advance(Duration.ofMinutes(5).minusSeconds(1));

        assertEquals("VERIFIED", service.verifyPhoneNumber(ACCOUNT_ID, otp(passcode)));
    }

    @Test
    void verifyPhoneNumberRejectsAnExpiredPasscode() {
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());
        String passcode = sendPasscode();

        clock.advance(Duration.ofMinutes(5));

        assertPasscodeRejected(passcode);
        assertEquals("UNVERIFIED", verificationStatus());
    }

    @Test
    void aWrongPasscodeUsesUpThePendingOne() {
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());
        String passcode = sendPasscode();

        assertPasscodeRejected(otherPasscodeThan(passcode));
        assertPasscodeRejected(passcode);
        assertEquals("UNVERIFIED", verificationStatus());
    }

    @Test
    void aNewPasscodeReplacesTheEarlierOne() {
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());
        String first = sendPasscode();
        String second = sendPasscode();
        while (second.equals(first)) {
            second = sendPasscode();
        }

        assertPasscodeRejected(first);
    }

    @Test
    void theLatestPasscodeVerifies() {
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());
        sendPasscode();
        String latest = sendPasscode();

        assertEquals("VERIFIED", service.verifyPhoneNumber(ACCOUNT_ID, otp(latest)));
    }

    @Test
    void verifyPhoneNumberWithoutAPasscodeSentIsRejected() {
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());

        assertPasscodeRejected("123456");
    }

    @Test
    void changingThePhoneNumberResetsTheVerification() {
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());
        service.verifyPhoneNumber(ACCOUNT_ID, otp(sendPasscode()));

        putPhoneNumber("+12065550199");
        assertEquals("UNVERIFIED", verificationStatus());

        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());
        assertEquals("UNVERIFIED", verificationStatus());
    }

    @Test
    void verifyPhoneNumberConflictsOnceThePhoneNumberChanged() {
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());
        String passcode = sendPasscode();

        putPhoneNumber("+12065550199");

        assertPasscodeConflicts(passcode);
        assertPasscodeConflicts(otherPasscodeThan(passcode));
        assertEquals("UNVERIFIED", verificationStatus());
    }

    @Test
    void aPasscodeSentToTheNewPhoneNumberVerifiesIt() {
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());
        sendPasscode();
        putPhoneNumber("+12065550199");

        service.sendPhoneNumberVerification(ACCOUNT_ID, mapper.createObjectNode(), "us-east-1");
        String passcode = passcodeOf(lastSms("+12065550199", "us-east-1"));

        assertEquals("VERIFIED", service.verifyPhoneNumber(ACCOUNT_ID, otp(passcode)));
        assertEquals("VERIFIED", verificationStatus());
    }

    @Test
    void changingThePhoneNumberBackKeepsThePendingPasscodeUnusable() {
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());
        String passcode = sendPasscode();
        putPhoneNumber("+12065550199");

        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());

        assertPasscodeConflicts(passcode);
        assertEquals("VERIFIED", service.verifyPhoneNumber(ACCOUNT_ID, otp(sendPasscode())));
    }

    @Test
    void anExpiredPasscodeIsRejectedAlsoAfterThePhoneNumberChanged() {
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());
        String passcode = sendPasscode();
        putPhoneNumber("+12065550199");

        clock.advance(Duration.ofMinutes(5));

        assertPasscodeRejected(passcode);
    }

    @Test
    void changingTheContactButNotItsPhoneNumberKeepsTheVerification() {
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());
        service.verifyPhoneNumber(ACCOUNT_ID, otp(sendPasscode()));

        ObjectNode changed = contactInformationRequest();
        contactOf(changed).put("FullName", "John Roe");
        service.putContactInformation(ACCOUNT_ID, changed);

        assertEquals("VERIFIED", verificationStatus());
    }

    @Test
    void rewritingThePhoneNumberWithOtherSpacingKeepsTheVerification() {
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());
        service.verifyPhoneNumber(ACCOUNT_ID, otp(sendPasscode()));

        putPhoneNumber("+1 (206) 555-0100");

        assertEquals("VERIFIED", verificationStatus());
    }

    @Test
    void rewritingThePhoneNumberWithOtherSpacingKeepsThePendingPasscode() {
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());
        String passcode = sendPasscode();

        putPhoneNumber("+1 206-555-0100");

        assertEquals("VERIFIED", service.verifyPhoneNumber(ACCOUNT_ID, otp(passcode)));
        assertEquals("VERIFIED", verificationStatus());
    }

    @Test
    void sendingAPasscodeToAVerifiedNumberKeepsItVerified() {
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());
        service.verifyPhoneNumber(ACCOUNT_ID, otp(sendPasscode()));

        assertEquals("PENDING",
                service.sendPhoneNumberVerification(ACCOUNT_ID, mapper.createObjectNode(), "us-east-1"));
        assertEquals("VERIFIED", verificationStatus());
    }

    @Test
    void sendPhoneNumberVerificationTextsTheNumberWithoutItsSpacing() {
        putPhoneNumber("+1 (206) 555-0100");

        service.sendPhoneNumberVerification(ACCOUNT_ID, mapper.createObjectNode(), "us-east-1");

        lastSms("+12065550100", "us-east-1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"+0 206 555 0100", "+1206555010012345", "+()"})
    void sendPhoneNumberVerificationRefusesANumberThatCannotReceiveSms(String phoneNumber) {
        putPhoneNumber(phoneNumber);

        AwsException error = assertThrows(AwsException.class,
                () -> service.sendPhoneNumberVerification(ACCOUNT_ID, mapper.createObjectNode(), "us-east-1"));

        assertEquals("ValidationException", error.getErrorCode());
        verify(sns, never()).publish(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void phoneVerificationNeedsContactInformation() {
        AwsException sendError = assertThrows(AwsException.class,
                () -> service.sendPhoneNumberVerification(ACCOUNT_ID, mapper.createObjectNode(), "us-east-1"));
        assertEquals("ResourceNotFoundException", sendError.getErrorCode());
        AwsException verifyError = assertThrows(AwsException.class,
                () -> service.verifyPhoneNumber(ACCOUNT_ID, otp("123456")));
        assertEquals("ResourceNotFoundException", verifyError.getErrorCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"12345", "1234567", "12345!"})
    void verifyPhoneNumberRejectsAnOtpOutsideTheModel(String passcode) {
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());

        assertInvalidParameter(() -> service.verifyPhoneNumber(ACCOUNT_ID, otp(passcode)), "Otp");
    }

    @Test
    void verifyPhoneNumberRequiresAnOtp() {
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());

        AwsException error = assertThrows(AwsException.class,
                () -> service.verifyPhoneNumber(ACCOUNT_ID, mapper.createObjectNode()));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void managementAccountVerifiesAMemberAccountsPhoneNumber() {
        String member = "111122223333";
        callerIsInAnOrganizationManagedBy(ACCOUNT_ID, new OrganizationAccount());
        ObjectNode contact = contactInformationRequest();
        contact.put("AccountId", member);
        service.putContactInformation(ACCOUNT_ID, contact);
        ObjectNode sendRequest = mapper.createObjectNode();
        sendRequest.put("AccountId", member);

        service.sendPhoneNumberVerification(ACCOUNT_ID, sendRequest, "us-east-1");
        ObjectNode verifyRequest = otp(passcodeOf(lastSms("+12065550100", "us-east-1")));
        verifyRequest.put("AccountId", member);

        assertEquals("VERIFIED", service.verifyPhoneNumber(ACCOUNT_ID, verifyRequest));
        assertEquals("VERIFIED",
                service.getContactInformation(member, mapper.createObjectNode()).verificationStatus());
    }

    @Test
    void clearRemovesPhoneVerifications() {
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());
        service.verifyPhoneNumber(ACCOUNT_ID, otp(sendPasscode()));

        service.clear();
        service.putContactInformation(ACCOUNT_ID, contactInformationRequest());

        assertEquals("UNVERIFIED", verificationStatus());
    }

    private String verificationStatus() {
        return service.getContactInformation(ACCOUNT_ID, mapper.createObjectNode()).verificationStatus();
    }

    /** Puts the contact information of the tests with the given phone number. */
    private void putPhoneNumber(String phoneNumber) {
        ObjectNode request = contactInformationRequest();
        contactOf(request).put("PhoneNumber", phoneNumber);
        service.putContactInformation(ACCOUNT_ID, request);
    }

    private String sendPasscode() {
        service.sendPhoneNumberVerification(ACCOUNT_ID, mapper.createObjectNode(), "us-east-1");
        return passcodeOf(lastSms("+12065550100", "us-east-1"));
    }

    private String lastSms(String phoneNumber, String region) {
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(sns, atLeastOnce()).publish(isNull(), isNull(), eq(phoneNumber), message.capture(),
                isNull(), isNull(), eq(region));
        return message.getValue();
    }

    private static String passcodeOf(String message) {
        return message.substring(message.length() - 6);
    }

    private static String otherPasscodeThan(String passcode) {
        return "000000".equals(passcode) ? "111111" : "000000";
    }

    private ObjectNode otp(String passcode) {
        ObjectNode request = mapper.createObjectNode();
        request.put("Otp", passcode);
        return request;
    }

    private void assertPasscodeRejected(String passcode) {
        AwsException error = assertThrows(AwsException.class,
                () -> service.verifyPhoneNumber(ACCOUNT_ID, otp(passcode)));
        assertEquals("ValidationException", error.getErrorCode());
        assertTrue(error.getMessage().contains("passcode"), error.getMessage());
    }

    private void assertPasscodeConflicts(String passcode) {
        AwsException error = assertThrows(AwsException.class,
                () -> service.verifyPhoneNumber(ACCOUNT_ID, otp(passcode)));
        assertEquals("ConflictException", error.getErrorCode());
        assertEquals(409, error.getHttpStatus());
    }

    private static OrganizationAccount organizationAccount(String joinedMethod, String status, Instant joined) {
        OrganizationAccount account = new OrganizationAccount();
        account.setId(ACCOUNT_ID);
        account.setName("Team Account");
        account.setJoinedMethod(joinedMethod);
        account.setStatus(status);
        account.setJoinedTimestamp(joined);
        return account;
    }

    private void assertContactInformationRejected(String member, String value) {
        ObjectNode request = contactInformationRequest();
        contactOf(request).put(member, value);
        AwsException error = assertThrows(AwsException.class,
                () -> service.putContactInformation(ACCOUNT_ID, request),
                member + "=" + value);
        assertEquals("ValidationException", error.getErrorCode());
        assertTrue(error.getMessage().contains(member), error.getMessage());
    }

    private static void assertInvalidParameter(Executable call, String member) {
        AwsException error = assertThrows(AwsException.class, call, member);
        assertEquals("ValidationException", error.getErrorCode());
        assertTrue(error.getMessage().startsWith("Invalid parameter at '" + member + "'"), error.getMessage());
    }

    private void callerIsInAnOrganizationManagedBy(String managementAccountId, OrganizationAccount caller) {
        Organization organization = new Organization();
        organization.setFeatureSet("ALL");
        organization.setMasterAccountId(managementAccountId);
        organization.setEnabledServicePrincipals(Map.of(ServicePrincipals.of("account"), Instant.EPOCH));
        when(organizations.describeOrganization(ACCOUNT_ID)).thenReturn(organization);
        when(organizations.describeAccount(ACCOUNT_ID, ACCOUNT_ID)).thenReturn(caller);
    }

    private static OrganizationAccount delegatedAdministrator() {
        OrganizationAccount account = new OrganizationAccount();
        account.setDelegatedServices(Map.of(ServicePrincipals.of("account"), Instant.EPOCH));
        return account;
    }

    private static void assertManagementAccountRefused(Executable call) {
        AwsException error = assertThrows(AwsException.class, call);
        assertEquals("AccessDeniedException", error.getErrorCode());
        assertEquals(403, error.getHttpStatus());
        assertTrue(error.getMessage().contains("management account of the organization"), error.getMessage());
    }
}
