package io.floci.aws.services.cloudfront;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.acm.AcmCertificateReferenceProvider.CertificateReference;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.model.Certificate;
import io.floci.aws.services.acm.model.CertificateStatus;
import io.floci.aws.services.acm.model.DomainValidation;
import io.floci.aws.services.acm.model.HttpRedirect;
import io.floci.aws.services.cloudfront.model.CacheBehavior;
import io.floci.aws.services.cloudfront.model.ConnectionGroup;
import io.floci.aws.services.cloudfront.model.DefaultCacheBehavior;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.DistributionConfig;
import io.floci.aws.services.cloudfront.model.DistributionTenant;
import io.floci.aws.services.cloudfront.model.DnsConfiguration;
import io.floci.aws.services.cloudfront.model.DomainConflict;
import io.floci.aws.services.cloudfront.model.Invalidation;
import io.floci.aws.services.cloudfront.model.ManagedCertificateDetails;
import io.floci.aws.services.cloudfront.model.ManagedCertificateRequest;
import io.floci.aws.services.cloudfront.model.Origin;
import io.floci.aws.services.cloudfront.model.TenantCustomizations;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.AliasTarget;
import io.floci.aws.services.route53.model.ResourceRecord;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import io.floci.aws.services.wafv2.WafV2Service;
import io.floci.aws.services.wafv2.model.WebAcl;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Distribution tenants in isolation: one account, one mocked storage factory. A tenant hangs off a
 * {@code tenant-only} distribution and a connection group, so most cases start from the
 * distribution that the CloudFront API requires to exist first.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CloudFrontDistributionTenantServiceTest {

    @Test
    void verifyDnsConfigurationReportsEachDomainByTheRecordsOfTheZoneThatAnswersForIt() {
        Route53Service route53 = mock(Route53Service.class);
        CloudFrontService service = service(acm(new HashMap<>(), CertificateStatus.ISSUED), route53);
        String endpoint = service.ensureDefaultConnectionGroup().getRoutingEndpoint();
        DistributionTenant tenant = create(service, tenantOnly(service), "dns", "cname.example.com",
                "alias.example.com", "elsewhere.example.com", "missing.example.com", "nozone.example.net");
        for (String zoned : List.of("cname.example.com", "alias.example.com", "elsewhere.example.com",
                "missing.example.com")) {
            when(route53.hasAuthoritativePublicZone(zoned)).thenReturn(true);
        }
        when(route53.publicRecordSets("cname.example.com", "CNAME"))
                .thenReturn(List.of(record("cname.example.com", "CNAME", endpoint.toUpperCase() + ".")));
        when(route53.publicRecordSets("alias.example.com", "AAAA"))
                .thenReturn(List.of(alias("alias.example.com", "AAAA", endpoint + ".")));
        when(route53.publicRecordSets("elsewhere.example.com", "CNAME"))
                .thenReturn(List.of(record("elsewhere.example.com", "CNAME", "d999999abcdef8.cloudfront.net")));
        when(route53.publicRecordSets("elsewhere.example.com", "A"))
                .thenReturn(List.of(alias("elsewhere.example.com", "A", "d999999abcdef8.cloudfront.net")));
        String invalid = "There is either a missing DNS record or the DNS record exists but it's using an incorrect "
                + "routing endpoint. Update the DNS record to point to the correct routing endpoint.";

        List<DnsConfiguration> all = service.verifyDnsConfiguration(tenant.getName(), null);
        List<DnsConfiguration> one = service.verifyDnsConfiguration(tenant.getArn(), "CNAME.example.com");

        assertEquals(List.of(new DnsConfiguration("cname.example.com", "valid-configuration", null),
                new DnsConfiguration("alias.example.com", "valid-configuration", null),
                new DnsConfiguration("elsewhere.example.com", "invalid-configuration", invalid),
                new DnsConfiguration("missing.example.com", "invalid-configuration", invalid),
                new DnsConfiguration("nozone.example.net", "unknown-configuration",
                        "CloudFront can't validate your DNS configuration.")), all);
        assertEquals(List.of(new DnsConfiguration("cname.example.com", "valid-configuration", null)), one);
    }

    @Test
    void verifyDnsConfigurationRefusesADomainTheTenantDoesNotHoldAndAnUnknownTenant() {
        CloudFrontService service = service(acm(new HashMap<>(), CertificateStatus.ISSUED),
                mock(Route53Service.class));
        String distributionId = tenantOnly(service);
        DistributionTenant tenant = create(service, distributionId, "dns", "shop.example.com");
        create(service, distributionId, "other", "other.example.com");
        String notHeld = "The specified domain name isn't associated with the distribution tenant. Specify another "
                + "domain name and try again.";

        AwsException malformed = assertThrows(AwsException.class,
                () -> service.verifyDnsConfiguration(tenant.getId(), "not a domain !! .."));
        AwsException missing = assertThrows(AwsException.class,
                () -> service.verifyDnsConfiguration("no-such-tenant", "shop.example.com"));

        assertEquals("InvalidArgument", malformed.getErrorCode());
        assertEquals(notHeld, malformed.getMessage());
        assertEquals(notHeld, errorMessage(() -> service.verifyDnsConfiguration(tenant.getId(),
                "other.example.com")));
        assertEquals("EntityNotFound", missing.getErrorCode());
        assertEquals("The specified distribution tenant doesn't exist.", missing.getMessage());
    }

    @Test
    void listDomainConflictsNeedsACertificateOnTheValidationResourceBeforeLookingAtTheDomain() {
        Map<String, Certificate> certificates = new HashMap<>();
        CloudFrontService service = service(acm(certificates, CertificateStatus.PENDING_VALIDATION),
                mock(Route53Service.class));
        String distributionId = tenantOnly(service);
        DistributionTenant pending = create(service, distributionId, "pending", selfHosted(null),
                "pending.example.com");
        DistributionTenant plain = create(service, distributionId, "plain", "plain.example.com");
        TenantCustomizations ownCertificate = new TenantCustomizations();
        ownCertificate.setCertificateArn("arn:aws:acm:us-east-1:" + ACCOUNT + ":certificate/own");
        DistributionTenant own = service.createDistributionTenant(distributionId, "own", List.of("own.example.com"),
                Map.of(), ownCertificate, null, null, null);
        Distribution viewer = distribution("direct");
        viewer.getConfig().setViewerCertificate(Map.of("ACMCertificateArn",
                "arn:aws:acm:us-east-1:" + ACCOUNT + ":certificate/viewer", "MinimumProtocolVersion", "TLSv1.2_2021",
                "SSLSupportMethod", "sni-only"));
        String certifiedDistribution = service.createDistribution(viewer, Map.of()).getId();
        String bareDistribution = service.createDistribution(distribution("direct"), Map.of()).getId();
        Distribution defaultCertificate = distribution("direct");
        defaultCertificate.getConfig().setViewerCertificate(Map.of("CloudFrontDefaultCertificate", "true"));
        String defaultCertificateDistribution = service.createDistribution(defaultCertificate, Map.of()).getId();
        String noCertificate = "There must be at least one certificate in the distribution tenant or distribution, "
                + "or there must be a managed certificate request";

        String pendingTenant = errorMessage(() -> service.listDomainConflicts("not a valid domain !!", null,
                pending.getId(), null, 100));
        String plainTenant = errorMessage(() -> service.listDomainConflicts("a".repeat(250) + ".example.com", null,
                plain.getId(), null, 100));
        String bare = errorMessage(() -> service.listDomainConflicts("x.example.com", bareDistribution, null, null,
                100));
        String onDefault = errorMessage(() -> service.listDomainConflicts("x.example.com",
                defaultCertificateDistribution, null, null, 100));
        certificates.get(pending.getManagedCertificateArn()).setStatus(CertificateStatus.ISSUED);

        assertEquals(noCertificate, pendingTenant);
        assertEquals(noCertificate, plainTenant);
        assertEquals(noCertificate, bare);
        assertEquals(noCertificate, onDefault);
        assertEquals(List.of(), service.listDomainConflicts("x.example.com", null, pending.getId(), null, 100));
        assertEquals(List.of(), service.listDomainConflicts("x.example.com", null, own.getId(), null, 100));
        assertEquals(List.of(), service.listDomainConflicts("x.example.com", certifiedDistribution, null, null, 100));
        assertEquals("The Domain specified is not valid.", errorMessage(() -> service.listDomainConflicts(" ",
                certifiedDistribution, null, null, 100)));
        assertEquals("An argument is invalid.", errorMessage(() -> service.listDomainConflicts("x.example.com",
                null, null, null, 100)));
        assertEquals("An argument is invalid.", errorMessage(() -> service.listDomainConflicts("x.example.com",
                certifiedDistribution, own.getId(), null, 100)));
        assertEquals("The specified distribution tenant doesn't exist.", errorMessage(() ->
                service.listDomainConflicts("x.example.com", null, "dt_missing", null, 100)));
        assertEquals("EntityNotFound", assertThrows(AwsException.class, () -> service.listDomainConflicts(
                "x.example.com", "EMISSING", null, null, 100)).getErrorCode());
    }

    @Test
    void listDomainConflictsListsOverlappingAliasesAndTenantDomainsOfEveryAccountInThePartitionHalfHidden() {
        CloudFrontService service = service(acm(new HashMap<>(), CertificateStatus.ISSUED),
                mock(Route53Service.class));
        String distributionId = tenantOnly(service);
        DistributionTenant target = create(service, distributionId, "target", selfHosted(null),
                "target.example.com");
        DistributionTenant exact = create(service, distributionId, "exact", "www.example.com");
        create(service, distributionId, "unrelated", "www.example.org", "deep.www.example.com");
        String wildcard = service.createDistribution(distribution("direct", "*.example.com"), Map.of()).getId();
        DistributionTenant elsewhere = new DistributionTenant();
        elsewhere.setId("dt_" + "A".repeat(27));
        elsewhere.setDomains(List.of("*.example.com"));
        elsewhere.setArn("arn:aws:cloudfront::111122223333:distribution-tenant/" + elsewhere.getId());
        DistributionTenant china = new DistributionTenant();
        china.setId("dt_" + "C".repeat(27));
        china.setDomains(List.of("*.example.com", "www.example.com"));
        china.setArn("arn:aws-cn:cloudfront::444455556666:distribution-tenant/" + china.getId());
        @SuppressWarnings("unchecked")
        AccountAwareStorageBackend<DistributionTenant> tenants =
                (AccountAwareStorageBackend<DistributionTenant>) stores.get("cloudfront-distribution-tenants.json");
        tenants.putForAccount("111122223333", elsewhere.getId(), elsewhere);
        tenants.putForAccount("444455556666", china.getId(), china);
        DomainConflict wildcardAlias = new DomainConflict("*.example.com", "distribution",
                "*******" + wildcard.substring(7), "******000000");
        DomainConflict otherAccount = new DomainConflict("*.example.com", "distribution-tenant",
                "***************AAAAAAAAAAAAAAA", "******223333");

        List<DomainConflict> forName = service.listDomainConflicts("WWW.example.com", null, target.getId(), null,
                100);
        List<DomainConflict> firstPage = service.listDomainConflicts("*.example.com", null, target.getId(), null, 2);
        List<DomainConflict> secondPage = service.listDomainConflicts("*.example.com", null, target.getId(),
                firstPage.getLast().marker(), 2);

        assertEquals(List.of(wildcardAlias, otherAccount, new DomainConflict("www.example.com",
                "distribution-tenant", "*".repeat(15) + exact.getId().substring(15), "******000000")), forName);
        assertEquals(List.of(wildcardAlias, otherAccount), firstPage);
        assertEquals(List.of("target.example.com", "www.example.com"),
                secondPage.stream().map(DomainConflict::domain).toList());
    }

    @Test
    void aTenantDomainIsServedByItsDistributionWithTheTenantsParametersInTheOrigins() {
        CloudFrontService service = service();
        Distribution parent = service.createDistribution(parameterized("{{customer}}.example-bucket.s3.us-east-1"
                + ".amazonaws.com", "/{{theme}}/{{edition}}"), Map.of());
        DistributionTenant acme = service.createDistributionTenant(parent.getId(), "acme", List.of("acme.example.com"),
                Map.of(), null, Map.of("customer", "acme"), null, null);
        service.createDistributionTenant(parent.getId(), "globex", List.of("globex.example.com"), Map.of(), null,
                Map.of("customer", "globex", "theme", "dark"), null, null);
        String routingEndpoint = service.getConnectionGroup(acme.getConnectionGroupId()).getRoutingEndpoint();

        Distribution acmeView = service.findByHost("ACME.example.com:443");
        Distribution globexView = service.findByHost("globex.example.com");

        assertEquals(parent.getId(), acmeView.getId());
        assertEquals(parent.getArn(), acmeView.getArn());
        assertEquals(routingEndpoint, acmeView.getDomainName());
        assertTrue(acmeView.getConfig().isEnabled());
        assertEquals("acme.example-bucket.s3.us-east-1.amazonaws.com",
                acmeView.getConfig().getOrigins().getFirst().getDomainName());
        assertEquals("/basic/{{edition}}", acmeView.getConfig().getOrigins().getFirst().getOriginPath());
        assertEquals("globex.example-bucket.s3.us-east-1.amazonaws.com",
                globexView.getConfig().getOrigins().getFirst().getDomainName());
        assertEquals("/dark/{{edition}}", globexView.getConfig().getOrigins().getFirst().getOriginPath());
        Distribution stored = service.getDistribution(parent.getId());
        assertEquals("-", stored.getDomainName());
        assertEquals("{{customer}}.example-bucket.s3.us-east-1.amazonaws.com",
                stored.getConfig().getOrigins().getFirst().getDomainName());
        assertNull(service.findByHost(parent.getId().toLowerCase() + ".cloudfront.localhost"));
        assertNull(service.findByHost(routingEndpoint));
    }

    @Test
    void aDisabledTenantOrDistributionStopsServingAndAnInactiveDomainIsNotServed() {
        Map<String, Certificate> certificates = new HashMap<>();
        CloudFrontService service = service(acm(certificates, CertificateStatus.PENDING_VALIDATION),
                mock(Route53Service.class));
        Distribution parent = service.createDistribution(parameterized("origin.example.com", ""), Map.of());
        service.createDistributionTenant(parent.getId(), "disabled", List.of("disabled.example.com"), Map.of(), null,
                Map.of(), null, false);
        DistributionTenant pending = create(service, parent.getId(), "pending", selfHosted(null),
                "pending.example.com");
        create(service, parent.getId(), "enabled", "enabled.example.com");

        Distribution disabledView = service.findByHost("disabled.example.com");
        Distribution inactive = service.findByHost("pending.example.com");
        certificates.get(pending.getManagedCertificateArn()).setStatus(CertificateStatus.ISSUED);
        Distribution issued = service.findByHost("pending.example.com");
        Distribution update = service.getDistribution(parent.getId());
        update.getConfig().setEnabled(false);
        service.updateDistribution(parent.getId(), update.getEtag(), update);

        assertEquals(parent.getId(), disabledView.getId());
        assertFalse(disabledView.getConfig().isEnabled());
        assertNull(inactive);
        assertTrue(issued.getConfig().isEnabled());
        assertEquals("issued", service.getDistributionTenant(pending.getId()).getManagedCertificateStatus());
        assertFalse(service.findByHost("enabled.example.com").getConfig().isEnabled());
    }

    @Test
    void aDisabledConnectionGroupStopsServingOnlyTheTenantsItCarries() {
        CloudFrontService service = service();
        Distribution parent = service.createDistribution(parameterized("origin.example.com", ""), Map.of());
        ConnectionGroup group = service.createConnectionGroup("edge", null, true, true, null, null);
        service.createDistributionTenant(parent.getId(), "edge", List.of("edge.example.com"), Map.of(), null, Map.of(),
                group.getId(), null);
        create(service, parent.getId(), "default", "default.example.com");

        boolean enabledBefore = service.findByHost("edge.example.com").getConfig().isEnabled();
        service.updateConnectionGroup(group.getId(), service.getConnectionGroup(group.getId()).getEtag(), null, false,
                null, null);
        Distribution disabledGroup = service.findByHost("edge.example.com");

        assertTrue(enabledBefore);
        assertEquals(group.getRoutingEndpoint(), disabledGroup.getDomainName());
        assertFalse(disabledGroup.getConfig().isEnabled());
        assertTrue(service.findByHost("default.example.com").getConfig().isEnabled());
    }

    @Test
    void anAcmFailureWhileSettlingAPendingClaimFailsTheLookupInsteadOfDroppingTheDomain() {
        AcmService acm = acm(new HashMap<>(), CertificateStatus.PENDING_VALIDATION);
        CloudFrontService service = service(acm, mock(Route53Service.class));
        Distribution parent = service.createDistribution(parameterized("origin.example.com", ""), Map.of());
        create(service, parent.getId(), "pending", selfHosted(null), "pending.example.com");
        doThrow(new AwsException("ThrottlingException", "Rate exceeded", 400))
                .when(acm).describeCertificate(anyString(), anyString());

        AwsException failure = assertThrows(AwsException.class, () -> service.findByHost("pending.example.com"));

        assertEquals("ThrottlingException", failure.getErrorCode());
    }

    @Test
    void anExactTenantDomainBeatsAWildcardAliasAndAWildcardTenantDomainIsServed() {
        CloudFrontService service = service();
        Distribution parent = service.createDistribution(parameterized("origin.example.com", ""), Map.of());
        String direct = service.createDistribution(distribution("direct", "*.example.com"), Map.of()).getId();
        create(service, parent.getId(), "shop", "shop.example.com");
        create(service, parent.getId(), "api", "*.api.example.com");
        DistributionTenant elsewhere = new DistributionTenant();
        elsewhere.setId("dt_" + "E".repeat(27));
        elsewhere.setDistributionId(parent.getId());
        elsewhere.setDomains(List.of("other.example.com"));
        @SuppressWarnings("unchecked")
        AccountAwareStorageBackend<DistributionTenant> tenants =
                (AccountAwareStorageBackend<DistributionTenant>) stores.get("cloudfront-distribution-tenants.json");
        tenants.putForAccount("111122223333", elsewhere.getId(), elsewhere);

        assertEquals(parent.getId(), service.findByHost("shop.example.com").getId());
        assertEquals(parent.getId(), service.findByHost("v1.api.example.com").getId());
        assertEquals(direct, service.findByHost("www.example.com").getId());
        assertEquals(direct, service.findByHost("other.example.com").getId());
        assertNull(service.findByHost("deep.v1.api.example.org"));
    }

    @Test
    void aDistributionKeepsTheConnectionModeItWasCreatedInAndOnlyATenantOnlyOneReportsTheDashDomainName() {
        CloudFrontService service = service();
        Distribution direct = service.createDistribution(distribution("direct"), Map.of());
        Distribution tenantOnly = service.createDistribution(parameterized("origin.example.com", ""), Map.of());
        String directEtag = direct.getEtag();
        String tenantOnlyEtag = tenantOnly.getEtag();

        // Each update is a new request body, as on the wire; the stored distribution is never edited in place.
        AwsException intoTenantOnly = assertThrows(AwsException.class,
                () -> service.updateDistribution(direct.getId(), directEtag, distribution("tenant-only")));
        Distribution toDirect = parameterized("origin.example.com", "");
        toDirect.getConfig().setConnectionMode("direct");
        AwsException outOfTenantOnly = assertThrows(AwsException.class,
                () -> service.updateDistribution(tenantOnly.getId(), tenantOnlyEtag, toDirect));
        Distribution omitted = distribution(null);
        omitted.getConfig().setComment("an omitted mode reads as direct");
        Distribution updated = service.updateDistribution(direct.getId(), directEtag, omitted);

        for (AwsException refusal : List.of(intoTenantOnly, outOfTenantOnly)) {
            assertEquals("IllegalUpdate", refusal.getErrorCode());
            assertEquals("You can't update the ConnectionMode field for this distribution.", refusal.getMessage());
            assertEquals(400, refusal.getHttpStatus());
        }
        assertEquals("tenant-only", service.getDistribution(tenantOnly.getId()).getConfig().getConnectionMode());
        assertEquals(tenantOnlyEtag, service.getDistribution(tenantOnly.getId()).getEtag());
        assertEquals("-", service.getDistribution(tenantOnly.getId()).getDomainName());
        assertTrue(direct.getDomainName().startsWith(direct.getId().toLowerCase() + "."), direct.getDomainName());
        assertEquals(direct.getDomainName(), updated.getDomainName());
        assertNotEquals(directEtag, updated.getEtag());
    }

    @Test
    void aTenantOnlyDistributionRefusesForwardedValuesAndAnOriginFieldWithMoreThanTwoOrUndefinedParameters() {
        CloudFrontService service = service();
        DefaultCacheBehavior legacyDefault = new DefaultCacheBehavior();
        legacyDefault.setTargetOriginId("origin1");
        legacyDefault.setForwardedValues(Map.of("QueryString", false));
        Distribution forwarded = parameterized("origin.example.com", "");
        forwarded.getConfig().setDefaultCacheBehavior(legacyDefault);
        CacheBehavior legacy = new CacheBehavior();
        legacy.setPathPattern("/legacy/*");
        legacy.setTargetOriginId("origin1");
        legacy.setForwardedValues(Map.of("QueryString", false));
        Distribution forwardedOnBehavior = parameterized("origin.example.com", "");
        forwardedOnBehavior.getConfig().setCacheBehaviors(List.of(legacy));
        Distribution threeInDomain = parameterized("{{customer}}-{{theme}}-{{edition}}.example.com", "");
        Distribution undefined = parameterized("origin.example.com", "/{{tenantPath}}");
        Distribution twoInPath = service.createDistribution(parameterized("origin.example.com",
                "/{{theme}}/{{edition}}"), Map.of());
        Distribution widened = parameterized("origin.example.com", "/{{customer}}/{{theme}}/{{edition}}");

        List<AwsException> forwardedValues = List.of(
                assertThrows(AwsException.class, () -> service.createDistribution(forwarded, Map.of())),
                assertThrows(AwsException.class, () -> service.createDistribution(forwardedOnBehavior, Map.of())));
        List<AwsException> tooMany = List.of(
                assertThrows(AwsException.class, () -> service.createDistribution(threeInDomain, Map.of())),
                assertThrows(AwsException.class,
                        () -> service.updateDistribution(twoInPath.getId(), twoInPath.getEtag(), widened)));
        AwsException notDefined = assertThrows(AwsException.class,
                () -> service.createDistribution(undefined, Map.of()));

        assertRefusals(forwardedValues, "You can't specify the ForwardedValues field for a multi-tenant distribution.");
        assertRefusals(tooMany, "Your request exceeds the maximum number of parameters per field. Specify fewer "
                + "parameters and try again.");
        assertRefusals(List.of(notDefined), "A parameter in the DistributionConfig doesn't exist in the "
                + "ParameterDefinitions list. Remove the parameter and try again.");
        assertEquals("/{{theme}}/{{edition}}",
                service.getDistribution(twoInPath.getId()).getConfig().getOrigins().getFirst().getOriginPath());
        assertEquals(twoInPath.getEtag(), service.getDistribution(twoInPath.getId()).getEtag());
        assertEquals(1, service.listDistributions(null, 100).size());
    }

    @Test
    void aRequiredParameterDefinitionWithADefaultValueIsNotAValidSchema() {
        CloudFrontService service = service();
        Distribution both = parameterized("origin.example.com", "");
        both.getConfig().setTenantConfig(CloudFrontTenantFixtures.tenantConfig(
                CloudFrontTenantFixtures.parameter("customer", true, "acme")));

        AwsException refusal = assertThrows(AwsException.class, () -> service.createDistribution(both, Map.of()));

        assertRefusals(List.of(refusal), "One or more parameter definition schemas aren't valid. Review the "
                + "parameters for the multi-tenant distribution and try again.");
        assertEquals(0, service.listDistributions(null, 100).size());
    }

    @Test
    void aDirectDistributionRefusesATemplatedOriginPathAndThenATenantConfig() {
        CloudFrontService service = service();
        Distribution templated = parameterized("origin.example.com", "/{{theme}}");
        templated.getConfig().setConnectionMode("direct");
        Distribution withTenantConfig = parameterized("origin.example.com", "/fixed");
        withTenantConfig.getConfig().setConnectionMode("direct");
        Distribution withoutMode = parameterized("origin.example.com", "/fixed");
        withoutMode.getConfig().setConnectionMode(null);

        AwsException path = assertThrows(AwsException.class, () -> service.createDistribution(templated, Map.of()));
        AwsException direct = assertThrows(AwsException.class,
                () -> service.createDistribution(withTenantConfig, Map.of()));
        AwsException omitted = assertThrows(AwsException.class,
                () -> service.createDistribution(withoutMode, Map.of()));

        assertRefusals(List.of(path), "The parameter originPath contains one or more parameters that are not valid.");
        assertRefusals(List.of(direct, omitted), "The parameter TenantConfig cannot be set for a direct distribution.");
        assertEquals(0, service.listDistributions(null, 100).size());
    }

    @Test
    void aDisabledDistributionTakesNoNewTenantBeforeItsParametersAreLookedAtButKeepsTheOnesItHas() {
        CloudFrontService service = service();
        Distribution disabled = withRequiredCustomer(parameterized("origin.example.com", "/{{customer}}"));
        disabled.getConfig().setEnabled(false);
        String disabledId = service.createDistribution(disabled, Map.of()).getId();
        Distribution enabled = service.createDistribution(parameterized("origin.example.com", ""), Map.of());
        DistributionTenant elsewhere = create(service, enabled.getId(), "elsewhere", "elsewhere.example.com");

        AwsException bare = assertThrows(AwsException.class, () -> service.createDistributionTenant(disabledId,
                "bare", List.of("bare.example.com"), Map.of(), null, Map.of(), null, null));
        AwsException given = assertThrows(AwsException.class, () -> service.createDistributionTenant(disabledId,
                "given", List.of("given.example.com"), Map.of(), null, Map.of("customer", "acme"), null, null));
        AwsException moved = assertThrows(AwsException.class, () -> service.updateDistributionTenant(
                elsewhere.getId(), elsewhere.getEtag(), disabledId, null, null, Map.of("customer", "acme"), null,
                null));
        Distribution enabling = withRequiredCustomer(parameterized("origin.example.com", "/{{customer}}"));
        service.updateDistribution(disabledId, service.getDistribution(disabledId).getEtag(), enabling);
        DistributionTenant accepted = service.createDistributionTenant(disabledId, "given",
                List.of("given.example.com"), Map.of(), null, Map.of("customer", "acme"), null, null);
        Distribution disabling = parameterized("origin.example.com", "");
        disabling.getConfig().setEnabled(false);
        service.updateDistribution(enabled.getId(), service.getDistribution(enabled.getId()).getEtag(), disabling);
        // Naming the tenant's own distribution, as a stack's update does, is no move onto a disabled one.
        DistributionTenant inPlace = service.updateDistributionTenant(elsewhere.getId(),
                service.getDistributionTenant(elsewhere.getId()).getEtag(), enabled.getId(), null, null, null, null,
                false);

        for (AwsException refusal : List.of(bare, given, moved)) {
            assertEquals("InvalidAssociation", refusal.getErrorCode());
            assertEquals("The specified multi-tenant distribution is disabled.", refusal.getMessage());
            assertEquals(409, refusal.getHttpStatus());
        }
        assertEquals(disabledId, accepted.getDistributionId());
        assertEquals(enabled.getId(), inPlace.getDistributionId());
        assertFalse(inPlace.getEnabled());
    }

    @Test
    void aTenantGivesEveryParameterItsDistributionRequiresOnCreateAndUpdate() {
        CloudFrontService service = service();
        Distribution parent = service.createDistribution(parameterized("origin.example.com", ""), Map.of());
        Distribution required = service.createDistribution(withRequiredCustomer(parameterized("origin.example.com",
                "/{{customer}}")), Map.of());
        DistributionTenant optional = service.createDistributionTenant(parent.getId(), "optional",
                List.of("optional.example.com"), Map.of(), null, Map.of("theme", "dark"), null, null);

        AwsException bare = assertThrows(AwsException.class, () -> service.createDistributionTenant(required.getId(),
                "bare", List.of("bare.example.com"), Map.of(), null, Map.of("theme", "dark"), null, null));
        DistributionTenant given = service.createDistributionTenant(required.getId(), "given",
                List.of("given.example.com"), Map.of(), null, Map.of("customer", "acme"), null, null);
        AwsException dropped = assertThrows(AwsException.class, () -> service.updateDistributionTenant(given.getId(),
                given.getEtag(), null, null, null, Map.of("theme", "dark"), null, null));
        AwsException moved = assertThrows(AwsException.class, () -> service.updateDistributionTenant(
                optional.getId(), optional.getEtag(), required.getId(), null, null, null, null, null));
        DistributionTenant kept = service.updateDistributionTenant(given.getId(), given.getEtag(), null, null, null,
                null, null, false);

        assertRefusals(List.of(bare, dropped, moved), "A parameter referenced in the multi-tenant distribution "
                + "configuration is missing. Specify the parameter and try again.");
        assertEquals(List.of("given"), service.listDistributionTenants(null, 100, required.getId(), null)
                .stream().map(DistributionTenant::getName).toList());
        assertEquals(Map.of("customer", "acme"), kept.getParameters());
        assertEquals(parent.getId(), service.getDistributionTenant(optional.getId()).getDistributionId());
    }

    /**
     * An enabled {@code tenant-only} distribution with one origin at {@code domainName} and {@code originPath}, whose
     * {@code TenantConfig} defines {@code customer} (optional, no default), {@code theme} (default {@code basic}) and
     * {@code edition} (optional, no default).
     */
    private static Distribution parameterized(String domainName, String originPath) {
        Origin origin = new Origin();
        origin.setId("origin1");
        origin.setDomainName(domainName);
        origin.setOriginPath(originPath);
        origin.setCustomOriginConfig(Map.of("HTTPPort", 80, "HTTPSPort", 443, "OriginProtocolPolicy", "https-only"));
        Distribution dist = distribution("tenant-only");
        dist.getConfig().setOrigins(List.of(origin));
        dist.getConfig().setTenantConfig(CloudFrontTenantFixtures.tenantConfig(
                CloudFrontTenantFixtures.parameter("customer", false, null),
                CloudFrontTenantFixtures.parameter("theme", false, "basic"),
                CloudFrontTenantFixtures.parameter("edition", false, null)));
        return dist;
    }

    /** {@code dist} with {@code customer} required, as a distribution whose tenants must each name one. */
    private static Distribution withRequiredCustomer(Distribution dist) {
        dist.getConfig().getTenantConfig().getParameterDefinitions().getFirst().getDefinition().getStringSchema()
                .setRequired(true);
        return dist;
    }

    /** Each refusal is the {@code InvalidArgument} 400 AWS answers with {@code message}. */
    private static void assertRefusals(List<AwsException> refusals, String message) {
        for (AwsException refusal : refusals) {
            assertEquals("InvalidArgument", refusal.getErrorCode());
            assertEquals(message, refusal.getMessage());
            assertEquals(400, refusal.getHttpStatus());
        }
    }

    private static final String ACCOUNT = "000000000000";

    private final Map<String, AccountAwareStorageBackend<?>> stores = new HashMap<>();

    private CloudFrontService service() {
        return new CloudFrontService(storageFactory(), config(), new RegionResolver("us-east-1", ACCOUNT));
    }

    /** The service with WAF wired in, so a web ACL a tenant names must be a {@code CLOUDFRONT} one that exists. */
    private CloudFrontService service(WafV2Service waf) {
        StorageFactory storageFactory = storageFactory();
        RegionResolver regionResolver = new RegionResolver("us-east-1", ACCOUNT);
        return new CloudFrontService(storageFactory, config(), regionResolver, null, null,
                new CloudFrontKeyValueStoreService(storageFactory, regionResolver), waf);
    }

    /** The service with ACM and Route 53 mocked, so a test sets a managed certificate's status and the DNS. */
    private CloudFrontService service(AcmService acm, Route53Service route53) {
        StorageFactory storageFactory = storageFactory();
        RegionResolver regionResolver = new RegionResolver("us-east-1", ACCOUNT);
        return new CloudFrontService(storageFactory, config(), regionResolver, null, null,
                new CloudFrontKeyValueStoreService(storageFactory, regionResolver), null, acm, route53);
    }

    /**
     * ACM answering each managed certificate CloudFront requests with {@code status}, held in {@code certificates}
     * by ARN, where a test can change it, and DescribeCertificate reading it from there.
     */
    private static AcmService acm(Map<String, Certificate> certificates, CertificateStatus status) {
        AcmService acm = mock(AcmService.class);
        when(acm.requestCloudFrontManagedCertificate(anyString(), any(), anyString(), anyString()))
                .thenAnswer(invocation -> {
                    List<String> domains = new ArrayList<>(List.of(invocation.getArgument(0, String.class)));
                    domains.addAll(invocation.getArgument(1));
                    Certificate certificate = new Certificate();
                    certificate.setArn("arn:aws:acm:" + invocation.getArgument(3) + ":" + ACCOUNT + ":certificate/"
                            + (certificates.size() + 1));
                    certificate.setDomainName(domains.getFirst());
                    certificate.setSubjectAlternativeNames(domains);
                    certificate.setStatus(status);
                    certificate.setDomainValidationOptions(domains.stream()
                            .map(domain -> new DomainValidation(domain, domain, "PENDING_VALIDATION", "HTTP", null,
                                    null, new HttpRedirect("http://" + domain + "/token.txt",
                                    "https://validation.example/" + domain + "/token.txt")))
                            .toList());
                    certificates.put(certificate.getArn(), certificate);
                    return certificate;
                });
        when(acm.describeCertificate(anyString(), anyString())).thenAnswer(invocation -> {
            Certificate certificate = certificates.get(invocation.getArgument(0, String.class));
            if (certificate == null) {
                throw new AwsException("ResourceNotFoundException", "Certificate not found", 400);
            }
            return certificate;
        });
        return acm;
    }

    private static ResourceRecordSet alias(String name, String type, String target) {
        AliasTarget aliasTarget = new AliasTarget();
        aliasTarget.setDnsName(target);
        ResourceRecordSet set = new ResourceRecordSet();
        set.setName(name);
        set.setType(type);
        set.setAliasTarget(aliasTarget);
        return set;
    }

    private static ResourceRecordSet record(String name, String type, String value) {
        ResourceRecordSet set = new ResourceRecordSet();
        set.setName(name);
        set.setType(type);
        set.setRecords(List.of(new ResourceRecord(value)));
        return set;
    }

    private static ManagedCertificateRequest selfHosted(String primaryDomainName) {
        return new ManagedCertificateRequest("self-hosted", primaryDomainName, null);
    }

    private static DistributionTenant create(CloudFrontService service, String distributionId, String name,
                                             ManagedCertificateRequest request, String... domains) {
        return service.createDistributionTenant(distributionId, name, List.of(domains), Map.of(), null, null, null,
                null, request);
    }

    private WafV2Service waf() {
        return new WafV2Service(storageFactory(), new RegionResolver("us-east-1", ACCOUNT), JacksonConfig.jsonMapper());
    }

    private static String webAcl(WafV2Service waf, String scope, String name) {
        return waf.createWebAcl(new WebAcl(), scope, name, "us-east-1").getArn();
    }

    private StorageFactory storageFactory() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> stores.computeIfAbsent(invocation.getArgument(1, String.class),
                        ignored -> AccountAwareStorageBackend.inMemory("000000000000")));
        return storageFactory;
    }

    private static EmulatorConfig config() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.DnsConfig dnsConfig = mock(EmulatorConfig.DnsConfig.class);
        EmulatorConfig.ServicesConfig servicesConfig = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.CloudFrontServiceConfig cloudFrontConfig = mock(EmulatorConfig.CloudFrontServiceConfig.class);

        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.hostname()).thenReturn(Optional.empty());
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
        when(config.dns()).thenReturn(dnsConfig);
        when(dnsConfig.extraSuffixes()).thenReturn(Optional.empty());
        when(config.services()).thenReturn(servicesConfig);
        when(servicesConfig.cloudfront()).thenReturn(cloudFrontConfig);
        when(cloudFrontConfig.domainSuffix()).thenReturn(Optional.empty());
        return config;
    }

    /** An enabled distribution in {@code connectionMode}, as a tenant can only join an enabled one. */
    private static Distribution distribution(String connectionMode, String... aliases) {
        DistributionConfig config = new DistributionConfig();
        config.setCallerReference("tenant-test-" + System.nanoTime());
        config.setEnabled(true);
        config.setConnectionMode(connectionMode);
        if (aliases.length > 0) {
            config.setAliases(List.of(aliases));
        }
        Distribution dist = new Distribution();
        dist.setConfig(config);
        return dist;
    }

    private static String tenantOnly(CloudFrontService service) {
        return service.createDistribution(distribution("tenant-only"), Map.of()).getId();
    }

    private static DistributionTenant create(CloudFrontService service, String distributionId, String name,
                                             String... domains) {
        return service.createDistributionTenant(distributionId, name, List.of(domains), Map.of(), null,
                null, null, null);
    }

    private static String errorCode(Runnable call) {
        return assertThrows(AwsException.class, call::run).getErrorCode();
    }

    private static String errorMessage(Runnable call) {
        return assertThrows(AwsException.class, call::run).getMessage();
    }

    @Test
    void aTenantStartsEnabledOnTheDefaultConnectionGroupWithItsDomainsActive() {
        CloudFrontService service = service();
        String distributionId = tenantOnly(service);

        DistributionTenant tenant = create(service, distributionId, "acme", "acme.example.com");

        assertTrue(tenant.getId().startsWith("dt_"));
        assertTrue(tenant.getArn().startsWith("arn:aws:cloudfront::" + ACCOUNT + ":distribution-tenant/"));
        assertTrue(tenant.getArn().endsWith("/" + tenant.getId()));
        assertEquals(distributionId, tenant.getDistributionId());
        assertEquals("acme", tenant.getName());
        assertTrue(tenant.getEnabled());
        assertEquals("Deployed", tenant.getStatus());
        assertEquals(List.of("acme.example.com"), tenant.getDomains());
        assertNotNull(tenant.getEtag());
        assertNotNull(tenant.getCreatedTime());
        ConnectionGroup defaultGroup = service.ensureDefaultConnectionGroup();
        assertEquals(defaultGroup.getId(), tenant.getConnectionGroupId());
    }

    @Test
    void aConnectionGroupStillReferencedByATenantCannotBeDeleted() {
        CloudFrontService service = service();
        String distributionId = tenantOnly(service);
        ConnectionGroup group = service.createConnectionGroup("edge", null, false, true, null, null);
        DistributionTenant tenant = service.createDistributionTenant(distributionId, "acme",
                List.of("acme.example.com"), Map.of(), null, null, group.getId(), false);

        assertEquals("CannotDeleteEntityWhileInUse",
                errorCode(() -> service.deleteConnectionGroup(group.getId(), group.getEtag())));

        service.deleteDistributionTenant(tenant.getId(), tenant.getEtag());
        service.deleteConnectionGroup(group.getId(), group.getEtag());
        assertEquals("EntityNotFound", errorCode(() -> service.getConnectionGroup(group.getId())));
    }

    @Test
    void aNamedConnectionGroupMustExistAndIsResolvedToItsId() {
        CloudFrontService service = service();
        String distributionId = tenantOnly(service);
        ConnectionGroup group = service.createConnectionGroup("edge", null, true, true, null, null);

        DistributionTenant tenant = service.createDistributionTenant(distributionId, "acme",
                List.of("acme.example.com"), Map.of(), null, null, group.getId(), false);
        assertEquals(group.getId(), tenant.getConnectionGroupId());
        assertFalse(tenant.getEnabled());

        assertEquals("EntityNotFound", errorCode(() -> service.createDistributionTenant(distributionId, "other",
                List.of("other.example.com"), Map.of(), null, null, "cg_missing", null)));
    }

    @Test
    void theDistributionMustExistAndBeTenantOnly() {
        CloudFrontService service = service();
        String direct = service.createDistribution(distribution("direct"), Map.of()).getId();
        String unset = service.createDistribution(distribution(null), Map.of()).getId();

        assertEquals("EntityNotFound", errorCode(() -> create(service, "EMISSING", "aaa1", "a.example.com")));
        assertEquals("InvalidArgument", errorCode(() -> create(service, direct, "aaa2", "a.example.com")));
        assertEquals("InvalidArgument", errorCode(() -> create(service, unset, "aaa3", "a.example.com")));
    }

    @Test
    void nameAndDomainsAreValidated() {
        CloudFrontService service = service();
        String distributionId = tenantOnly(service);

        assertEquals("InvalidArgument", errorCode(() -> create(service, distributionId, "", "a.example.com")));
        assertEquals("InvalidArgument", errorCode(() -> create(service, distributionId, "ab", "a.example.com")));
        assertEquals("InvalidArgument", errorCode(() -> create(service, distributionId, "-bad-", "a.example.com")));
        assertEquals("InvalidArgument", errorCode(() -> create(service, distributionId, "good-name")));
        assertEquals("InvalidArgument", errorCode(() -> create(service, distributionId, "good-name",
                "a.example.com", "A.EXAMPLE.COM")));
        assertEquals("EntityLimitExceeded", errorCode(() -> create(service, distributionId, "good-name",
                "1.example.com", "2.example.com", "3.example.com", "4.example.com", "5.example.com",
                "6.example.com")));
    }

    @Test
    void aNameIsUniquePerAccount() {
        CloudFrontService service = service();
        String distributionId = tenantOnly(service);
        create(service, distributionId, "acme", "acme.example.com");

        assertEquals("EntityAlreadyExists", errorCode(() -> create(service, distributionId, "acme",
                "other.example.com")));
    }

    @Test
    void aDomainIsUniqueAcrossTenantsAndDistributionAliases() {
        CloudFrontService service = service();
        String distributionId = tenantOnly(service);
        service.createDistribution(distribution("direct", "www.taken.example.com"), Map.of());
        create(service, distributionId, "acme", "acme.example.com");

        assertEquals("CNAMEAlreadyExists", errorCode(() -> create(service, distributionId, "beta",
                "ACME.example.com")));
        assertEquals("CNAMEAlreadyExists", errorCode(() -> create(service, distributionId, "gamma",
                "www.taken.example.com")));
        assertEquals("CNAMEAlreadyExists", errorCode(() -> service.createDistribution(
                distribution("direct", "acme.example.com"), Map.of())));
    }

    @Test
    void parametersAndCustomizationsAreStoredAndValidated() {
        CloudFrontService service = service();
        String distributionId = tenantOnly(service);
        TenantCustomizations customizations = new TenantCustomizations();
        customizations.setWebAclAction("override");
        customizations.setWebAclArn("arn:aws:wafv2:us-east-1:000000000000:global/webacl/x/y");
        customizations.setGeoRestrictionType("whitelist");
        customizations.setGeoLocations(List.of("US", "CA"));
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("origin_path", "/acme");

        DistributionTenant tenant = service.createDistributionTenant(distributionId, "acme",
                List.of("acme.example.com"), Map.of(), customizations, parameters, null, null);
        assertEquals("override", tenant.getCustomizations().getWebAclAction());
        assertEquals(List.of("US", "CA"), tenant.getCustomizations().getGeoLocations());
        assertEquals(Map.of("origin_path", "/acme"), tenant.getParameters());

        TenantCustomizations badAction = new TenantCustomizations();
        badAction.setWebAclAction("bogus");
        assertEquals("InvalidArgument", errorCode(() -> service.createDistributionTenant(distributionId, "bad1",
                List.of("b1.example.com"), Map.of(), badAction, null, null, null)));
        TenantCustomizations badGeo = new TenantCustomizations();
        badGeo.setGeoRestrictionType("bogus");
        assertEquals("InvalidArgument", errorCode(() -> service.createDistributionTenant(distributionId, "bad2",
                List.of("b2.example.com"), Map.of(), badGeo, null, null, null)));
        Map<String, String> badParameter = Map.of("not valid!", "x");
        assertEquals("InvalidArgument", errorCode(() -> service.createDistributionTenant(distributionId, "bad3",
                List.of("b3.example.com"), Map.of(), null, badParameter, null, null)));
    }

    @Test
    void aTenantIsReadByIdNameArnAndDomain() {
        CloudFrontService service = service();
        String distributionId = tenantOnly(service);
        DistributionTenant tenant = create(service, distributionId, "acme", "acme.example.com");

        assertEquals(tenant.getId(), service.getDistributionTenant(tenant.getId()).getId());
        assertEquals(tenant.getId(), service.getDistributionTenant("acme").getId());
        assertEquals(tenant.getId(), service.getDistributionTenant(tenant.getArn()).getId());
        assertEquals(tenant.getId(), service.getDistributionTenantByDomain("ACME.example.com").getId());

        assertEquals("EntityNotFound", errorCode(() -> service.getDistributionTenant("dt_missing")));
        assertEquals("EntityNotFound", errorCode(() -> service.getDistributionTenant(
                "arn:aws:cloudfront::000000000000:distribution-tenant/dt_missing")));
        assertEquals("EntityNotFound", errorCode(() -> service.getDistributionTenantByDomain("no.example.com")));
    }

    @Test
    void writesRequireTheCurrentEtagAndRotateIt() {
        CloudFrontService service = service();
        String distributionId = tenantOnly(service);
        DistributionTenant tenant = create(service, distributionId, "acme", "acme.example.com");
        String id = tenant.getId();
        String first = tenant.getEtag();

        assertEquals("InvalidIfMatchVersion", errorCode(() -> service.updateDistributionTenant(id, null,
                null, null, null, null, null, false)));
        assertEquals("PreconditionFailed", errorCode(() -> service.updateDistributionTenant(id, "stale",
                null, null, null, null, null, false)));
        assertEquals("EntityNotFound", errorCode(() -> service.updateDistributionTenant("dt_missing", first,
                null, null, null, null, null, false)));

        DistributionTenant updated = service.updateDistributionTenant(id, first, null,
                List.of("new.example.com"), null, Map.of("k", "v"), null, false);
        assertNotEquals(first, updated.getEtag());
        assertFalse(updated.getEnabled());
        assertEquals(List.of("new.example.com"), updated.getDomains());
        assertEquals(Map.of("k", "v"), updated.getParameters());
        assertEquals("PreconditionFailed", errorCode(() -> service.updateDistributionTenant(id, first,
                null, null, null, null, null, true)));
    }

    @Test
    void anUpdateKeepsWhatItOmitsAndChecksDomainsAgainstOtherTenants() {
        CloudFrontService service = service();
        String distributionId = tenantOnly(service);
        DistributionTenant acme = create(service, distributionId, "acme", "acme.example.com");
        create(service, distributionId, "beta", "beta.example.com");

        DistributionTenant touched = service.updateDistributionTenant(acme.getId(), acme.getEtag(), null,
                null, null, null, null, null);
        assertEquals(List.of("acme.example.com"), touched.getDomains());
        assertTrue(touched.getEnabled());

        assertEquals("CNAMEAlreadyExists", errorCode(() -> service.updateDistributionTenant(acme.getId(),
                touched.getEtag(), null, List.of("beta.example.com"), null, null, null, null)));
        DistributionTenant same = service.updateDistributionTenant(acme.getId(), touched.getEtag(), null,
                List.of("acme.example.com", "extra.example.com"), null, null, null, null);
        assertEquals(2, same.getDomains().size());
    }

    @Test
    void anUpdateCanMoveTheTenantToAnotherTenantOnlyDistributionOrGroup() {
        CloudFrontService service = service();
        String first = tenantOnly(service);
        String second = tenantOnly(service);
        String direct = service.createDistribution(distribution("direct"), Map.of()).getId();
        ConnectionGroup group = service.createConnectionGroup("edge", null, true, true, null, null);
        DistributionTenant tenant = create(service, first, "acme", "acme.example.com");

        DistributionTenant moved = service.updateDistributionTenant(tenant.getId(), tenant.getEtag(), second,
                null, null, null, group.getId(), null);
        assertEquals(second, moved.getDistributionId());
        assertEquals(group.getId(), moved.getConnectionGroupId());

        assertEquals("InvalidArgument", errorCode(() -> service.updateDistributionTenant(tenant.getId(),
                moved.getEtag(), direct, null, null, null, null, null)));
        assertEquals("EntityNotFound", errorCode(() -> service.updateDistributionTenant(tenant.getId(),
                moved.getEtag(), "EMISSING", null, null, null, null, null)));
        assertEquals("EntityNotFound", errorCode(() -> service.updateDistributionTenant(tenant.getId(),
                moved.getEtag(), null, null, null, null, "cg_missing", null)));
    }

    @Test
    void aDeleteNeedsAnIfMatchADisabledTenantAndRemovesItsTags() {
        CloudFrontService service = service();
        String distributionId = tenantOnly(service);
        DistributionTenant tenant = service.createDistributionTenant(distributionId, "acme",
                List.of("acme.example.com"), Map.of("env", "test"), null, null, null, null);
        assertEquals(Map.of("env", "test"), service.listTagsForResource(tenant.getArn()));
        String id = tenant.getId();

        assertEquals("InvalidIfMatchVersion", errorCode(() -> service.deleteDistributionTenant(id, null)));
        assertEquals("PreconditionFailed", errorCode(() -> service.deleteDistributionTenant(id, "stale")));
        assertEquals("ResourceNotDisabled", errorCode(() -> service.deleteDistributionTenant(id,
                tenant.getEtag())));

        DistributionTenant disabled = service.updateDistributionTenant(id, tenant.getEtag(), null, null, null,
                null, null, false);
        service.deleteDistributionTenant(id, disabled.getEtag());

        assertEquals("EntityNotFound", errorCode(() -> service.getDistributionTenant(id)));
        assertEquals("EntityNotFound", errorCode(() -> service.deleteDistributionTenant(id, disabled.getEtag())));
        assertTrue(service.listTagsForResource(tenant.getArn()).isEmpty());
        create(service, distributionId, "acme", "acme.example.com");
    }

    @Test
    void tagResourceWorksOnATenantArn() {
        CloudFrontService service = service();
        String distributionId = tenantOnly(service);
        DistributionTenant tenant = create(service, distributionId, "acme", "acme.example.com");

        service.tagResource(tenant.getArn(), Map.of("team", "edge"));
        assertEquals(Map.of("team", "edge"), service.listTagsForResource(tenant.getArn()));
        service.untagResource(tenant.getArn(), List.of("team"));
        assertTrue(service.listTagsForResource(tenant.getArn()).isEmpty());
    }

    @Test
    void listingFiltersByDistributionAndConnectionGroupAndPages() {
        CloudFrontService service = service();
        String first = tenantOnly(service);
        String second = tenantOnly(service);
        ConnectionGroup group = service.createConnectionGroup("edge", null, true, true, null, null);
        create(service, first, "alpha", "alpha.example.com");
        create(service, first, "beta", "beta.example.com");
        service.createDistributionTenant(second, "gamma", List.of("gamma.example.com"), Map.of(), null, null,
                group.getId(), null);

        assertEquals(List.of("alpha", "beta", "gamma"), names(service.listDistributionTenants(null, 100, null, null)));
        assertEquals(List.of("alpha", "beta"), names(service.listDistributionTenants(null, 100, first, null)));
        assertEquals(List.of("gamma"), names(service.listDistributionTenants(null, 100, null, group.getId())));
        assertEquals(List.of("gamma"), names(service.listDistributionTenants(null, 100, second, group.getId())));
        assertEquals(List.of("beta", "gamma"), names(service.listDistributionTenants("alpha", 100, null, null)));
        assertEquals(List.of("alpha", "beta"), names(service.listDistributionTenants(null, 2, null, null)));
    }

    @Test
    void listingByCustomizationNeedsExactlyOneFilter() {
        CloudFrontService service = service();
        String distributionId = tenantOnly(service);
        TenantCustomizations withAcl = new TenantCustomizations();
        withAcl.setWebAclAction("override");
        withAcl.setWebAclArn("arn:aws:wafv2:us-east-1:000000000000:global/webacl/x/y");
        TenantCustomizations withCert = new TenantCustomizations();
        withCert.setCertificateArn("arn:aws:acm:us-east-1:000000000000:certificate/abc");
        service.createDistributionTenant(distributionId, "acl", List.of("acl.example.com"), Map.of(), withAcl,
                null, null, null);
        service.createDistributionTenant(distributionId, "cert", List.of("cert.example.com"), Map.of(),
                withCert, null, null, null);
        create(service, distributionId, "plain", "plain.example.com");

        assertEquals(List.of("acl"), names(service.listDistributionTenantsByCustomization(null, 100,
                withAcl.getWebAclArn(), null)));
        assertEquals(List.of("cert"), names(service.listDistributionTenantsByCustomization(null, 100, null,
                withCert.getCertificateArn())));
        assertEquals("InvalidArgument", errorCode(() -> service.listDistributionTenantsByCustomization(null,
                100, null, null)));
        assertEquals("InvalidArgument", errorCode(() -> service.listDistributionTenantsByCustomization(null,
                100, "a", "b")));
    }

    @Test
    void aTenantDomainCannotBeClaimedThroughAssociateAlias() {
        CloudFrontService service = service();
        String distributionId = tenantOnly(service);
        create(service, distributionId, "acme", "acme.example.com");
        Distribution direct = service.createDistribution(distribution("direct"), Map.of());

        assertEquals("CNAMEAlreadyExists",
                errorCode(() -> service.associateAlias(direct.getId(), "ACME.example.com")));

        List<String> aliases = service.getDistribution(direct.getId()).getConfig().getAliases();
        assertTrue(aliases == null || aliases.isEmpty(), "a refused alias must leave the target untouched");
    }

    @Test
    void aParameterWithoutNameOrValueIsInvalidArgumentOnCreateAndUpdate() {
        CloudFrontService service = service();
        String distributionId = tenantOnly(service);
        DistributionTenant tenant = create(service, distributionId, "acme", "acme.example.com");
        Map<String, String> noName = new LinkedHashMap<>();
        noName.put(null, "x");
        Map<String, String> noValue = new LinkedHashMap<>();
        noValue.put("origin_path", null);

        for (Map<String, String> parameters : List.of(noName, noValue)) {
            assertEquals("InvalidArgument", errorCode(() -> service.createDistributionTenant(distributionId,
                    "bad", List.of("bad.example.com"), Map.of(), null, parameters, null, null)));
            assertEquals("InvalidArgument", errorCode(() -> service.updateDistributionTenant(tenant.getId(),
                    tenant.getEtag(), null, null, null, parameters, null, null)));
        }
    }

    @Test
    void aWebAclWithoutAnActionIsInvalidArgumentOnCreateAndUpdate() {
        CloudFrontService service = service();
        String distributionId = tenantOnly(service);
        DistributionTenant tenant = create(service, distributionId, "acme", "acme.example.com");
        TenantCustomizations arnOnly = new TenantCustomizations();
        arnOnly.setWebAclArn("arn:aws:wafv2:us-east-1:000000000000:global/webacl/x/y");

        assertEquals("InvalidArgument", errorCode(() -> service.createDistributionTenant(distributionId,
                "bad", List.of("bad.example.com"), Map.of(), arnOnly, null, null, null)));
        assertEquals("InvalidArgument", errorCode(() -> service.updateDistributionTenant(tenant.getId(),
                tenant.getEtag(), null, null, arnOnly, null, null, null)));
    }

    private static List<String> names(List<DistributionTenant> tenants) {
        return tenants.stream().map(DistributionTenant::getName).toList();
    }

    @Test
    void tenantErrorsUseTheSentencesAwsReturns() {
        CloudFrontService service = service();
        String distributionId = tenantOnly(service);
        service.createDistribution(distribution("direct", "www.taken.example.com"), Map.of());
        DistributionTenant tenant = create(service, distributionId, "acme", "acme.example.com");
        String id = tenant.getId();
        String missingTenant = "The specified distribution tenant doesn't exist.";
        String taken = "One or more of the CNAMEs you provided are already associated with a different resource.";

        assertEquals(missingTenant, errorMessage(() -> service.getDistributionTenant("dt_missing")));
        assertEquals(missingTenant, errorMessage(() -> service.getDistributionTenantByDomain("ghost.example.com")));
        assertEquals("The specified distribution does not exist.",
                errorMessage(() -> create(service, "EMISSING", "beta", "beta.example.com")));
        assertEquals("You must disable the distribution tenant before you can delete it.",
                errorMessage(() -> service.deleteDistributionTenant(id, tenant.getEtag())));
        assertEquals("Your request is missing requirements for this operation. Update your request and try again.",
                errorMessage(() -> service.deleteDistributionTenant(id, "stale")));
        assertEquals(taken, errorMessage(() -> create(service, distributionId, "beta", "ACME.example.com")));
        assertEquals(taken, errorMessage(() -> create(service, distributionId, "gamma", "www.taken.example.com")));
        assertEquals(taken, errorMessage(() -> service.createDistribution(
                distribution("direct", "WWW.taken.example.com"), Map.of())));
        assertEquals(taken, errorMessage(() -> service.createDistribution(
                distribution("direct", "acme.example.com"), Map.of())));
    }

    @Test
    void aNewTenantIdHasTheShapeCloudFrontIssues() {
        CloudFrontService service = service();

        DistributionTenant tenant = create(service, tenantOnly(service), "acme", "acme.example.com");

        assertTrue(tenant.getId().matches("dt_[A-Za-z0-9]{27}"), tenant.getId());
    }

    @Test
    void associatingAWebAclMakesItTheTenantsOverrideAndDisassociatingRemovesIt() {
        WafV2Service waf = waf();
        CloudFrontService service = service(waf);
        String aclArn = webAcl(waf, "CLOUDFRONT", "edge");
        DistributionTenant tenant = create(service, tenantOnly(service), "acme", "acme.example.com");
        String createdEtag = tenant.getEtag();

        DistributionTenant associated = service.associateDistributionTenantWebAcl(tenant.getId(), aclArn, createdEtag);
        String associatedEtag = associated.getEtag();

        assertEquals("override", associated.getCustomizations().getWebAclAction());
        assertEquals(aclArn, associated.getCustomizations().getWebAclArn());
        assertNotEquals(createdEtag, associatedEtag);
        assertEquals(List.of("acme"), names(service.listDistributionTenantsByCustomization(null, 100, aclArn, null)));

        DistributionTenant cleared = service.disassociateDistributionTenantWebAcl(tenant.getId(), associatedEtag);

        assertNull(cleared.getCustomizations());
        assertNotEquals(associatedEtag, cleared.getEtag());
        assertEquals(List.of(), service.listDistributionTenantsByCustomization(null, 100, aclArn, null));
    }

    @Test
    void disassociatingATenantWithNoWebAclSucceedsAndLeavesItUnchanged() {
        CloudFrontService service = service();
        String distributionId = tenantOnly(service);
        DistributionTenant bare = create(service, distributionId, "acme", "acme.example.com");
        TenantCustomizations disable = new TenantCustomizations();
        disable.setWebAclAction("disable");
        DistributionTenant disabled = service.createDistributionTenant(distributionId, "beta",
                List.of("beta.example.com"), Map.of(), disable, null, null, null);

        assertEquals(bare.getEtag(),
                service.disassociateDistributionTenantWebAcl(bare.getId(), bare.getEtag()).getEtag());
        DistributionTenant kept = service.disassociateDistributionTenantWebAcl(disabled.getId(), disabled.getEtag());
        assertEquals(disabled.getEtag(), kept.getEtag());
        assertEquals("disable", kept.getCustomizations().getWebAclAction());
    }

    @Test
    void aTenantsWebAclMustBeACloudFrontWebAclThatExists() {
        WafV2Service waf = waf();
        CloudFrontService service = service(waf);
        String regional = webAcl(waf, "REGIONAL", "regional");
        String missing = "arn:aws:wafv2:us-east-1:" + ACCOUNT
                + ":global/webacl/missing/00000000-0000-0000-0000-000000000000";
        String invalid = "The specified web ACL isn't valid. Specify a web ACL that was previously validated "
                + "and try again.";
        String distributionId = tenantOnly(service);
        DistributionTenant tenant = create(service, distributionId, "acme", "acme.example.com");

        for (String arn : new String[] {missing, regional, "not-an-arn"}) {
            AwsException refused = assertThrows(AwsException.class,
                    () -> service.associateDistributionTenantWebAcl(tenant.getId(), arn, tenant.getEtag()));
            assertEquals("InvalidArgument", refused.getErrorCode());
            assertEquals(invalid, refused.getMessage());
            TenantCustomizations override = new TenantCustomizations();
            override.setWebAclAction("override");
            override.setWebAclArn(arn);
            assertEquals(invalid, errorMessage(() -> service.createDistributionTenant(distributionId, "beta",
                    List.of("beta.example.com"), Map.of(), override, null, null, null)));
            assertEquals(invalid, errorMessage(() -> service.updateDistributionTenant(tenant.getId(),
                    tenant.getEtag(), null, null, override, null, null, null)));
        }
        assertEquals(tenant.getEtag(), service.getDistributionTenant(tenant.getId()).getEtag());
        assertEquals(List.of("acme"), names(service.listDistributionTenants(null, 100, distributionId, null)));
    }

    @Test
    void anUpdateMayKeepAWebAclThatWasDeletedButNotNameAnotherMissingOne() {
        WafV2Service waf = waf();
        CloudFrontService service = service(waf);
        WebAcl acl = waf.createWebAcl(new WebAcl(), "CLOUDFRONT", "edge", "us-east-1");
        TenantCustomizations kept = new TenantCustomizations();
        kept.setWebAclAction("override");
        kept.setWebAclArn(acl.getArn());
        DistributionTenant tenant = service.createDistributionTenant(tenantOnly(service), "acme",
                List.of("acme.example.com"), Map.of(), kept, null, null, null);
        waf.deleteWebAcl("CLOUDFRONT", acl.getId(), "edge", acl.getLockToken());

        DistributionTenant updated = service.updateDistributionTenant(tenant.getId(), tenant.getEtag(), null,
                List.of("acme.example.com", "www.acme.example.com"), kept, null, null, null);

        assertEquals(acl.getArn(), updated.getCustomizations().getWebAclArn());
        TenantCustomizations other = new TenantCustomizations();
        other.setWebAclAction("override");
        other.setWebAclArn(acl.getArn().replace("/edge/", "/other/"));
        assertEquals("InvalidArgument", errorCode(() -> service.updateDistributionTenant(tenant.getId(),
                updated.getEtag(), null, null, other, null, null, null)));
    }

    @Test
    void aReplayedTenantBatchAnswersWithTheOriginalAndItsReferenceWithOtherPathsIsRefused() {
        CloudFrontService service = service();
        String distributionId = tenantOnly(service);
        DistributionTenant a = create(service, distributionId, "alpha", "alpha.example.com");
        DistributionTenant b = create(service, distributionId, "bravo", "bravo.example.com");

        Invalidation original = service.createInvalidationForDistributionTenant(a.getId(), batch("r", "/x", "/y"));
        Invalidation replay = service.createInvalidationForDistributionTenant(a.getId(), batch("r", "/y", "/x"));
        AwsException reused = assertThrows(AwsException.class,
                () -> service.createInvalidationForDistributionTenant(a.getId(), batch("r", "/z")));
        Invalidation elsewhere = service.createInvalidationForDistributionTenant(b.getId(), batch("r", "/x", "/y"));

        assertEquals(original.getId(), replay.getId());
        assertEquals("InvalidArgument", reused.getErrorCode());
        assertEquals("Your request contains a caller reference that was used for a previous invalidation batch "
                + "for the same distribution.", reused.getMessage());
        assertNotEquals(original.getId(), elsewhere.getId());
        assertEquals(List.of(original.getId()),
                ids(service.listInvalidationsForDistributionTenant(a.getId(), null, 100)));
        assertEquals(List.of("/x", "/y"), service.getInvalidationForDistributionTenant(a.getId(), original.getId())
                .getPaths());
    }

    @Test
    void aTenantInvalidationChecksTheIdFormatThenTheBatchThenTheTenant() {
        CloudFrontService service = service();
        Supplier<Invalidation> refusedBatch = () -> {
            throw new AwsException("InconsistentQuantities", "batch", 400);
        };

        assertEquals("InvalidArgument",
                errorCode(() -> service.createInvalidationForDistributionTenant("NOSUCHTENANT", refusedBatch)));
        assertEquals("InconsistentQuantities", errorCode(
                () -> service.createInvalidationForDistributionTenant("dt_" + "A".repeat(27), refusedBatch)));
        assertEquals("EntityNotFound", errorCode(
                () -> service.createInvalidationForDistributionTenant("dt_" + "A".repeat(27), invalidation("/*"))));
    }

    @Test
    void aManagedCertificateCoversTheTenantsDomainsWithThePrimaryFirstAndNoWildcard() {
        Map<String, Certificate> certificates = new HashMap<>();
        AcmService acm = acm(certificates, CertificateStatus.ISSUED);
        CloudFrontService service = service(acm, mock(Route53Service.class));
        String distributionId = tenantOnly(service);

        DistributionTenant tenant = create(service, distributionId, "shop",
                new ManagedCertificateRequest("self-hosted", "B.example.com", "disabled"),
                "a.example.com", "*.wild.example.com", "b.example.com");

        verify(acm).requestCloudFrontManagedCertificate("b.example.com", List.of("a.example.com"), "DISABLED",
                "us-east-1");
        ManagedCertificateDetails details = service.getManagedCertificateDetails(tenant.getId());
        assertEquals(tenant.getManagedCertificateArn(), details.certificateArn());
        assertTrue(details.certificateArn().startsWith("arn:aws:acm:us-east-1:"));
        assertEquals("issued", details.certificateStatus());
        assertEquals("self-hosted", details.validationTokenHost());
        assertEquals(List.of("b.example.com", "a.example.com"),
                details.validationTokenDetails().stream().map(ManagedCertificateDetails.ValidationTokenDetail::domain)
                        .toList());
        assertEquals("http://b.example.com/token.txt", details.validationTokenDetails().getFirst().redirectFrom());
        assertFalse(service.readDistributionTenant(tenant.getId()).awaitsManagedCertificate());
        assertEquals(tenant.getManagedCertificateArn(),
                service.getManagedCertificateDetails(tenant.getArn()).certificateArn());
        assertEquals(tenant.getManagedCertificateArn(), service.getManagedCertificateDetails("shop").certificateArn());
    }

    @Test
    void aPendingCertificateLeavesItsDomainsInactiveAndOpenToAnotherTenantUntilItIsIssued() {
        Map<String, Certificate> certificates = new HashMap<>();
        CloudFrontService service = service(acm(certificates, CertificateStatus.PENDING_VALIDATION),
                mock(Route53Service.class));
        String distributionId = tenantOnly(service);
        DistributionTenant first = create(service, distributionId, "first", selfHosted(null), "shop.example.com");

        DistributionTenant second = create(service, distributionId, "second", selfHosted(null), "shop.example.com");
        assertEquals("CNAMEAlreadyExists", errorCode(() -> service.createDistribution(
                distribution("direct", "shop.example.com"), Map.of())));
        assertTrue(first.awaitsManagedCertificate());
        assertEquals("pending-validation", service.getManagedCertificateDetails(first.getId()).certificateStatus());
        String pendingEtag = first.getEtag();

        certificates.get(first.getManagedCertificateArn()).setStatus(CertificateStatus.ISSUED);
        String listedStatus = service.listDistributionTenants(null, 100, distributionId, null).getFirst()
                .getManagedCertificateStatus();
        DistributionTenant issued = service.readDistributionTenant(first.getId());

        assertNotEquals(second.getId(), first.getId());
        assertFalse(issued.awaitsManagedCertificate());
        assertEquals("issued", issued.getManagedCertificateStatus());
        assertNotEquals(pendingEtag, issued.getEtag());
        assertEquals("issued", listedStatus);
        assertEquals("CNAMEAlreadyExists",
                errorCode(() -> create(service, distributionId, "third", "shop.example.com")));
    }

    @Test
    void aCloudFrontHostedRequestNeedsEachDomainPointingAtTheConnectionGroup() {
        Map<String, Certificate> certificates = new HashMap<>();
        AcmService acm = acm(certificates, CertificateStatus.ISSUED);
        Route53Service route53 = mock(Route53Service.class);
        CloudFrontService service = service(acm, route53);
        String distributionId = tenantOnly(service);
        String endpoint = service.ensureDefaultConnectionGroup().getRoutingEndpoint();
        ManagedCertificateRequest cloudFront = new ManagedCertificateRequest("cloudfront", null, null);
        String unverified = "The provided Domain Name is not valid. Could not verify Domain Name ownership. "
                + "It may not be pointing to a valid CloudFront resource.";

        AwsException refused = assertThrows(AwsException.class,
                () -> create(service, distributionId, "nodns", cloudFront, "shop.example.com"));
        when(route53.publicRecordSets("shop.example.com", "CNAME"))
                .thenReturn(List.of(record("shop.example.com", "CNAME", "elsewhere.example.net")));
        assertEquals(unverified, errorMessage(() -> create(service, distributionId, "other", cloudFront,
                "shop.example.com")));
        verify(acm, never()).requestCloudFrontManagedCertificate(anyString(), any(), anyString(), anyString());
        assertEquals(List.of(), names(service.listDistributionTenants(null, 100, distributionId, null)));

        when(route53.publicRecordSets("shop.example.com", "CNAME"))
                .thenReturn(List.of(record("shop.example.com", "CNAME", endpoint.toUpperCase() + ".")));
        when(route53.publicRecordSets("_cf-challenge.api.example.com", "TXT"))
                .thenReturn(List.of(record("_cf-challenge.api.example.com", "TXT", "\"" + endpoint + "\"")));
        when(route53.publicRecordSets("_www.example.com", "TXT"))
                .thenReturn(List.of(record("_www.example.com", "TXT", "\"" + endpoint + "\"")));
        when(route53.isPublicZoneApex("example.com")).thenReturn(true);
        when(route53.publicRecordSets("_.example.com", "TXT"))
                .thenReturn(List.of(record("_.example.com", "TXT", "\"" + endpoint + "\"")));
        DistributionTenant tenant = create(service, distributionId, "pointed", cloudFront,
                "shop.example.com", "api.example.com", "www.example.com", "example.com");

        assertEquals("InvalidArgument", refused.getErrorCode());
        assertEquals(unverified, refused.getMessage());
        assertEquals("cloudfront", service.getManagedCertificateDetails(tenant.getId()).validationTokenHost());
        verify(acm).requestCloudFrontManagedCertificate(eq("shop.example.com"),
                eq(List.of("api.example.com", "www.example.com", "example.com")), anyString(), anyString());
    }

    @Test
    void aMalformedManagedCertificateRequestIsRefusedBeforeAnythingIsCreated() {
        Map<String, Certificate> certificates = new HashMap<>();
        CloudFrontService service = service(acm(certificates, CertificateStatus.ISSUED), mock(Route53Service.class));
        String distributionId = tenantOnly(service);

        for (ManagedCertificateRequest request : List.of(
                new ManagedCertificateRequest(null, null, null),
                new ManagedCertificateRequest("aws", null, null),
                new ManagedCertificateRequest("self-hosted", null, "on"),
                new ManagedCertificateRequest("self-hosted", "other.example.com", null),
                new ManagedCertificateRequest("self-hosted", "*.example.com", null))) {
            assertEquals("InvalidArgument",
                    errorCode(() -> create(service, distributionId, "shop", request, "shop.example.com")));
        }
        assertEquals("InvalidArgument", errorCode(() -> create(service, distributionId, "wild",
                selfHosted(null), "*.example.com")));
        assertEquals(List.of(), names(service.listDistributionTenants(null, 100, distributionId, null)));
        assertTrue(certificates.isEmpty());
    }

    @Test
    void managedCertificateDetailsAreEmptyWithoutARequestAndNotFoundForAnUnknownTenant() {
        CloudFrontService service = service(acm(new HashMap<>(), CertificateStatus.ISSUED),
                mock(Route53Service.class));
        DistributionTenant tenant = create(service, tenantOnly(service), "plain", "plain.example.com");

        ManagedCertificateDetails details = service.getManagedCertificateDetails(tenant.getId());
        AwsException unknown = assertThrows(AwsException.class,
                () -> service.getManagedCertificateDetails("dt_" + "A".repeat(27)));

        assertNull(details.certificateArn());
        assertNull(details.certificateStatus());
        assertNull(details.validationTokenHost());
        assertEquals(List.of(), details.validationTokenDetails());
        assertEquals("EntityNotFound", unknown.getErrorCode());
        assertEquals("The specified distribution tenant doesn't exist.", unknown.getMessage());
    }

    @Test
    void aCertificateDeletedFromAcmLeavesTheStatusTheTenantLastRecorded() {
        Map<String, Certificate> certificates = new HashMap<>();
        CloudFrontService service = service(acm(certificates, CertificateStatus.ISSUED), mock(Route53Service.class));
        DistributionTenant tenant = create(service, tenantOnly(service), "shop", selfHosted(null), "shop.example.com");
        String etag = tenant.getEtag();

        certificates.clear();
        ManagedCertificateDetails details = service.getManagedCertificateDetails(tenant.getId());

        assertEquals(tenant.getManagedCertificateArn(), details.certificateArn());
        assertEquals("issued", details.certificateStatus());
        assertEquals(List.of(), details.validationTokenDetails());
        assertEquals(etag, service.readDistributionTenant(tenant.getId()).getEtag());
    }

    @Test
    void anUpdateWhoseCertificateAcmRefusesLeavesTheTenantAsItWas() {
        AcmService acm = acm(new HashMap<>(), CertificateStatus.ISSUED);
        doThrow(new AwsException("ValidationException", "refused", 400))
                .when(acm)
                .requestCloudFrontManagedCertificate(eq("refused.example.com"), any(), anyString(), anyString());
        CloudFrontService service = service(acm, mock(Route53Service.class));
        DistributionTenant tenant = create(service, tenantOnly(service), "shop", "shop.example.com");
        String etag = tenant.getEtag();

        assertEquals("ValidationException", errorCode(() -> service.updateDistributionTenant(tenant.getId(), etag,
                null, List.of("refused.example.com"), null, null, null, false, selfHosted(null))));

        DistributionTenant unchanged = service.readDistributionTenant(tenant.getId());
        assertEquals(List.of("shop.example.com"), unchanged.getDomains());
        assertTrue(unchanged.getEnabled());
        assertNull(unchanged.getManagedCertificateArn());
        assertEquals(etag, unchanged.getEtag());
    }

    @Test
    void aCreateThatCannotBeStoredDeletesTheCertificateItRequested() {
        AccountAwareStorageBackend<DistributionTenant> failing = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        doThrow(new IllegalStateException("store unavailable")).when(failing).put(anyString(), any());
        stores.put("cloudfront-distribution-tenants.json", failing);
        Map<String, Certificate> certificates = new HashMap<>();
        AcmService acm = acm(certificates, CertificateStatus.ISSUED);
        CloudFrontService service = service(acm, mock(Route53Service.class));
        String distributionId = tenantOnly(service);

        assertThrows(IllegalStateException.class,
                () -> create(service, distributionId, "shop", selfHosted(null), "shop.example.com"));

        String requested = certificates.keySet().iterator().next();
        verify(acm).deleteCertificate(requested, "us-east-1");
        assertEquals(List.of(), names(service.listDistributionTenants(null, 100, distributionId, null)));
    }

    @Test
    void anUpdateThatCannotBeStoredDropsTheNewCertificateFromTheTenantAndDeletesIt() {
        AccountAwareStorageBackend<DistributionTenant> failing = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        stores.put("cloudfront-distribution-tenants.json", failing);
        Map<String, Certificate> certificates = new HashMap<>();
        AcmService acm = acm(certificates, CertificateStatus.ISSUED);
        CloudFrontService service = service(acm, mock(Route53Service.class));
        DistributionTenant tenant = create(service, tenantOnly(service), "shop", "shop.example.com");
        doThrow(new IllegalStateException("store unavailable")).when(failing).put(anyString(), any());

        assertThrows(IllegalStateException.class, () -> service.updateDistributionTenant(tenant.getId(),
                tenant.getEtag(), null, null, null, null, null, null, selfHosted(null)));

        String requested = certificates.keySet().iterator().next();
        verify(acm).deleteCertificate(requested, "us-east-1");
        assertNull(service.getDistributionTenant(tenant.getId()).getManagedCertificateArn());
        assertTrue(service.acmCertificateReferences().stream()
                .noneMatch(reference -> requested.equals(reference.certificateArn())));
    }

    @Test
    void aTenantsManagedCertificateIsReportedToAcmAsInUseByTheTenant() {
        CloudFrontService service = service(acm(new HashMap<>(), CertificateStatus.ISSUED),
                mock(Route53Service.class));
        DistributionTenant tenant = create(service, tenantOnly(service), "shop", selfHosted(null),
                "shop.example.com");

        assertTrue(service.acmCertificateReferences().contains(
                new CertificateReference(tenant.getManagedCertificateArn(), tenant.getArn())));
    }

    @Test
    void aDomainClaimedTwiceAnswersWithTheTenantNotAwaitingItsCertificateThenTheEarliest() {
        Map<String, Certificate> certificates = new HashMap<>();
        CloudFrontService service = service(acm(certificates, CertificateStatus.PENDING_VALIDATION),
                mock(Route53Service.class));
        String distributionId = tenantOnly(service);
        DistributionTenant pending = create(service, distributionId, "pending", selfHosted(null), "shop.example.com");
        DistributionTenant active = create(service, distributionId, "active", "shop.example.com");
        pending.setCreatedTime(active.getCreatedTime().minusSeconds(60));

        String whilePending = service.getDistributionTenantByDomain("shop.example.com").getName();
        certificates.get(pending.getManagedCertificateArn()).setStatus(CertificateStatus.ISSUED);
        String onceIssued = service.getDistributionTenantByDomain("SHOP.example.com").getName();
        active.setCreatedTime(pending.getCreatedTime().minusSeconds(60));
        String earlierActive = service.getDistributionTenantByDomain("shop.example.com").getName();

        assertEquals("active", whilePending);
        assertEquals("pending", onceIssued);
        assertEquals("active", earlierActive, "the earliest claimant answers, in either creation order");
    }

    @Test
    void anUpdateWithARequestGetsACertificateForTheDomainsAsTheUpdateLeavesThem() {
        Map<String, Certificate> certificates = new HashMap<>();
        AcmService acm = acm(certificates, CertificateStatus.ISSUED);
        CloudFrontService service = service(acm, mock(Route53Service.class));
        DistributionTenant tenant = create(service, tenantOnly(service), "shop", "shop.example.com");
        String etag = tenant.getEtag();

        DistributionTenant updated = service.updateDistributionTenant(tenant.getId(), etag, null,
                List.of("shop.example.com", "www.shop.example.com"), null, null, null, null, selfHosted(null));

        verify(acm).requestCloudFrontManagedCertificate("shop.example.com", List.of("www.shop.example.com"),
                "ENABLED", "us-east-1");
        assertNotNull(updated.getManagedCertificateArn());
        assertNotEquals(etag, updated.getEtag());
        assertEquals("issued", service.getManagedCertificateDetails(tenant.getId()).certificateStatus());
    }

    @Test
    void webAclCallsAndDeleteCheckTheIdShapeThenIfMatchThenTheTenantThenItsEtag() {
        CloudFrontService service = service();
        DistributionTenant tenant = create(service, tenantOnly(service), "acme", "acme.example.com");
        String unknown = "dt_" + "A".repeat(27);
        String acl = "arn:aws:wafv2:us-east-1:" + ACCOUNT + ":global/webacl/edge/1";
        String stale = "Your request is missing requirements for this operation. Update your request and try again.";

        for (String malformed : new String[] {"NOSUCHTENANT", "dt_short", "dt-" + "A".repeat(27)}) {
            AwsException refused = assertThrows(AwsException.class,
                    () -> service.associateDistributionTenantWebAcl(malformed, acl, null));
            assertEquals("InvalidArgument", refused.getErrorCode());
            assertEquals("Id format is invalid", refused.getMessage());
            assertEquals("InvalidArgument",
                    errorCode(() -> service.disassociateDistributionTenantWebAcl(malformed, null)));
            assertEquals("InvalidArgument", errorCode(() -> service.deleteDistributionTenant(malformed, null)));
        }
        assertEquals("InvalidIfMatchVersion",
                errorCode(() -> service.associateDistributionTenantWebAcl(unknown, acl, null)));
        assertEquals("EntityNotFound",
                errorCode(() -> service.associateDistributionTenantWebAcl(unknown, acl, tenant.getEtag())));
        assertEquals("EntityNotFound",
                errorCode(() -> service.disassociateDistributionTenantWebAcl(unknown, tenant.getEtag())));
        AwsException precondition = assertThrows(AwsException.class,
                () -> service.associateDistributionTenantWebAcl(tenant.getId(), acl, "E000000000000"));
        assertEquals("PreconditionFailed", precondition.getErrorCode());
        assertEquals(stale, precondition.getMessage());
        assertEquals(stale, errorMessage(() -> service.disassociateDistributionTenantWebAcl(tenant.getId(), "E0")));
    }

    @Test
    void aTenantStoredUnderAnOlderShorterIdIsStillReachable() {
        CloudFrontService service = service();
        DistributionTenant tenant = create(service, tenantOnly(service), "acme", "acme.example.com");
        String legacyId = "dt_" + "B".repeat(24);
        @SuppressWarnings("unchecked")
        AccountAwareStorageBackend<DistributionTenant> tenants =
                (AccountAwareStorageBackend<DistributionTenant>) stores.get("cloudfront-distribution-tenants.json");
        tenants.delete(tenant.getId());
        tenant.setId(legacyId);
        tenants.put(legacyId, tenant);

        Invalidation created = service.createInvalidationForDistributionTenant(legacyId, invalidation("/a"));

        assertEquals(created.getId(), service.getInvalidationForDistributionTenant(legacyId, created.getId()).getId());
        DistributionTenant disabled = service.updateDistributionTenant(legacyId, tenant.getEtag(), null, null, null,
                null, null, false);
        service.deleteDistributionTenant(legacyId, disabled.getEtag());
        assertEquals("EntityNotFound", errorCode(() -> service.getDistributionTenant(legacyId)));
    }

    @Test
    void aTenantsInvalidationsAreListedMostRecentFirstAndStayWithIt() {
        CloudFrontService service = service();
        String distributionId = tenantOnly(service);
        DistributionTenant a = create(service, distributionId, "acme", "acme.example.com");
        DistributionTenant b = create(service, distributionId, "beta", "beta.example.com");
        Invalidation first = service.createInvalidationForDistributionTenant(a.getId(), invalidation("/one/*"));
        Invalidation second = service.createInvalidationForDistributionTenant(a.getId(), invalidation("/two/*"));
        Invalidation third = service.createInvalidationForDistributionTenant(a.getId(), invalidation("/three/*"));
        Invalidation other = service.createInvalidationForDistributionTenant(b.getId(), invalidation("/*"));

        assertEquals("Completed", first.getStatus());
        assertEquals(List.of("/two/*"), service.getInvalidationForDistributionTenant(a.getId(), second.getId())
                .getPaths());
        assertEquals(List.of(third.getId(), second.getId(), first.getId()),
                ids(service.listInvalidationsForDistributionTenant(a.getId(), null, 100)));
        assertEquals(List.of(second.getId(), first.getId()),
                ids(service.listInvalidationsForDistributionTenant(a.getId(), third.getId(), 100)));
        assertEquals(List.of(other.getId()), ids(service.listInvalidationsForDistributionTenant(b.getId(), null, 100)));
        AwsException notTheirs = assertThrows(AwsException.class,
                () -> service.getInvalidationForDistributionTenant(b.getId(), first.getId()));
        assertEquals("EntityNotFound", notTheirs.getErrorCode());
        assertEquals("The specified invalidation does not exist.", notTheirs.getMessage());
        assertEquals(List.of(), service.listInvalidations(distributionId, null, 100));
    }

    @Test
    void tenantInvalidationCallsAnswerAMalformedOrUnknownTenantAsAwsDoes() {
        CloudFrontService service = service();
        String unknown = "dt_" + "C".repeat(27);
        String missingTenant = "The specified distribution tenant doesn't exist.";

        AwsException malformedCreate = assertThrows(AwsException.class,
                () -> service.createInvalidationForDistributionTenant("NOSUCHTENANT", invalidation("/*")));
        assertEquals("InvalidArgument", malformedCreate.getErrorCode());
        assertEquals("Id format is invalid", malformedCreate.getMessage());
        AwsException malformedGet = assertThrows(AwsException.class,
                () -> service.getInvalidationForDistributionTenant("NOSUCHTENANT", "IABC"));
        assertEquals("EntityNotFound", malformedGet.getErrorCode());
        assertEquals(404, malformedGet.getHttpStatus());
        assertEquals("DistributionTenantId format is invalid", malformedGet.getMessage());
        assertEquals(missingTenant,
                errorMessage(() -> service.createInvalidationForDistributionTenant(unknown, invalidation("/*"))));
        assertEquals(missingTenant, errorMessage(() -> service.getInvalidationForDistributionTenant(unknown, "IABC")));
        assertEquals(missingTenant,
                errorMessage(() -> service.listInvalidationsForDistributionTenant(unknown, null, 100)));
    }

    @Test
    void deletingATenantDropsItsInvalidations() {
        CloudFrontService service = service();
        DistributionTenant tenant = service.createDistributionTenant(tenantOnly(service), "acme",
                List.of("acme.example.com"), Map.of(), null, null, null, false);
        service.createInvalidationForDistributionTenant(tenant.getId(), invalidation("/*"));
        AccountAwareStorageBackend<?> invalidations = stores.get("cloudfront-tenant-invalidations.json");
        assertTrue(invalidations.get(tenant.getId()).isPresent());

        service.deleteDistributionTenant(tenant.getId(), tenant.getEtag());

        assertFalse(invalidations.get(tenant.getId()).isPresent());
    }

    private static Supplier<Invalidation> invalidation(String path) {
        return batch("ref-" + System.nanoTime(), path);
    }

    private static Supplier<Invalidation> batch(String callerReference, String... paths) {
        return () -> {
            Invalidation invalidation = new Invalidation();
            invalidation.setCallerReference(callerReference);
            invalidation.setPaths(List.of(paths));
            return invalidation;
        };
    }

    private static List<String> ids(List<Invalidation> invalidations) {
        return invalidations.stream().map(Invalidation::getId).toList();
    }
}
