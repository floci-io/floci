package io.floci.aws.services.ses;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.ses.model.AccountSuppressionAttributes;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.Contact;
import io.floci.aws.services.ses.model.ContactList;
import io.floci.aws.services.ses.model.CustomVerificationEmailTemplate;
import io.floci.aws.services.ses.model.DedicatedIpPool;
import io.floci.aws.services.ses.model.EmailTemplate;
import io.floci.aws.services.ses.model.Identity;
import io.floci.aws.services.ses.model.IdentityCertificate;
import io.floci.aws.services.ses.model.SentEmail;
import io.floci.aws.services.ses.model.SuppressedDestination;
import io.floci.aws.services.ses.model.Tenant;
import io.floci.aws.services.ses.model.TenantResourceAssociation;
import io.floci.core.storage.InMemoryStorage;
import tools.jackson.databind.ObjectMapper;

import java.security.SecureRandom;
import java.time.Clock;

import static org.mockito.Mockito.mock;

/**
 * Builds a {@link SesService} for unit tests without the fourteen-argument constructor. Every domain
 * is backed by an in-memory store by default; tests override only the collaborators they care about
 * ({@link #smtpRelay}, {@link #clock}, {@link #route53Service}) and reach the underlying stores they
 * need to seed or inspect through the getters. Adding a store to a domain service only touches this
 * builder rather than every facade test.
 */
final class SesServiceTestBuilder {

    private final InMemoryStorage<String, Identity> identityStore = new InMemoryStorage<>();
    private final InMemoryStorage<String, SentEmail> emailStore = new InMemoryStorage<>();
    private final InMemoryStorage<String, EmailTemplate> templateStore = new InMemoryStorage<>();
    private final InMemoryStorage<String, ConfigurationSet> configSetStore = new InMemoryStorage<>();
    private final InMemoryStorage<String, SuppressedDestination> suppressionStore = new InMemoryStorage<>();
    private final InMemoryStorage<String, AccountSuppressionAttributes> accountSuppressionStore = new InMemoryStorage<>();
    private final InMemoryStorage<String, DedicatedIpPool> dedicatedIpPoolStore = new InMemoryStorage<>();
    private final InMemoryStorage<String, ContactList> contactListStore = new InMemoryStorage<>();
    private final InMemoryStorage<String, Contact> contactStore = new InMemoryStorage<>();
    private final InMemoryStorage<String, String> policyStore = new InMemoryStorage<>();
    private final InMemoryStorage<String, CustomVerificationEmailTemplate> cvetStore = new InMemoryStorage<>();
    private final InMemoryStorage<String, Tenant> tenantStore = new InMemoryStorage<>();
    private final InMemoryStorage<String, TenantResourceAssociation> tenantAssociationStore =
            new InMemoryStorage<>();
    private final InMemoryStorage<String, IdentityCertificate> certificateStore = new InMemoryStorage<>();

    private SmtpRelay smtpRelay = mock(SmtpRelay.class);
    // Default null, matching the production null-Route53 case: SesIdentityService treats a null
    // Route53Service as "DNS lookup disabled" for DKIM record checks. Tests that exercise the lookup
    // opt in via route53Service(...).
    private Route53Service route53Service = null;
    private ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private Clock clock = Clock.systemUTC();
    // Built by build(); exposed so tests can reach the domain services directly now that the facade
    // no longer forwards their operations.
    private SesContactService contactService;
    private SesSuppressionService suppressionService;
    private SesConfigurationSetService configSetService;
    private SesIdentityService identityService;
    private SesCvetService cvetService;
    private SesSentEmailService sentEmailService;
    private SesIdentityCertificateService certificateService;
    private final SesAccountService accountService =
            new SesAccountService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                    new InMemoryStorage<>());

    static SesServiceTestBuilder create() {
        return new SesServiceTestBuilder();
    }

    SesServiceTestBuilder smtpRelay(SmtpRelay smtpRelay) {
        this.smtpRelay = smtpRelay;
        return this;
    }

    SesServiceTestBuilder route53Service(Route53Service route53Service) {
        this.route53Service = route53Service;
        return this;
    }

    SesServiceTestBuilder objectMapper(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        return this;
    }

    // Shared by the contact, receipt-rule, and facade timestamps — pass a MutableClock to drive
    // time-dependent behavior (e.g. the DKIM lookup cache TTL).
    SesServiceTestBuilder clock(Clock clock) {
        this.clock = clock;
        return this;
    }

    InMemoryStorage<String, Identity> identityStore() {
        return identityStore;
    }

    InMemoryStorage<String, EmailTemplate> templateStore() {
        return templateStore;
    }

    InMemoryStorage<String, SentEmail> emailStore() {
        return emailStore;
    }

    InMemoryStorage<String, ConfigurationSet> configSetStore() {
        return configSetStore;
    }

    InMemoryStorage<String, SuppressedDestination> suppressionStore() {
        return suppressionStore;
    }

    InMemoryStorage<String, AccountSuppressionAttributes> accountSuppressionStore() {
        return accountSuppressionStore;
    }

    InMemoryStorage<String, Contact> contactStore() {
        return contactStore;
    }

    InMemoryStorage<String, ContactList> contactListStore() {
        return contactListStore;
    }

    SesContactService contactService() {
        if (contactService == null) {
            throw new IllegalStateException("call build() first");
        }
        return contactService;
    }

    SesSuppressionService suppressionService() {
        if (suppressionService == null) {
            throw new IllegalStateException("call build() first");
        }
        return suppressionService;
    }

    SesConfigurationSetService configSetService() {
        if (configSetService == null) {
            throw new IllegalStateException("call build() first");
        }
        return configSetService;
    }

    SesSentEmailService sentEmailService() {
        if (sentEmailService == null) {
            throw new IllegalStateException("call build() first");
        }
        return sentEmailService;
    }

    SesCvetService cvetService() {
        if (cvetService == null) {
            throw new IllegalStateException("call build() first");
        }
        return cvetService;
    }

    SesIdentityService identityService() {
        if (identityService == null) {
            throw new IllegalStateException("call build() first");
        }
        return identityService;
    }

    SesAccountService accountService() {
        return accountService;
    }

    SesIdentityCertificateService certificateService() {
        if (certificateService == null) {
            throw new IllegalStateException("call build() first");
        }
        return certificateService;
    }

    SesService build() {
        configSetService = new SesConfigurationSetService(configSetStore, mock(SesEventPublisher.class),
                new RegionResolver("us-east-1", "000000000000"));
        contactService = new SesContactService(contactListStore, contactStore, configSetService, clock);
        suppressionService = new SesSuppressionService(suppressionStore, accountSuppressionStore,
                new InMemoryStorage<>());
        identityService = new SesIdentityService(identityStore, route53Service, clock);
        sentEmailService = new SesSentEmailService(emailStore);
        cvetService = new SesCvetService(cvetStore);
        certificateService = new SesIdentityCertificateService(certificateStore, identityService,
                mock(AcmService.class), clock);
        return new SesService(
                identityService,
                sentEmailService,
                new SesTemplateService(templateStore, objectMapper, new SecureRandom(), clock),
                configSetService,
                suppressionService,
                new SesDedicatedIpService(dedicatedIpPoolStore),
                contactService,
                new SesPolicyService(policyStore, objectMapper),
                cvetService,
                new SesTenantService(tenantStore, tenantAssociationStore, clock, new SecureRandom()),
                new SesMultiRegionEndpointService(new InMemoryStorage<>(), clock, new SecureRandom()),
                certificateService,
                accountService,
                smtpRelay);
    }
}
