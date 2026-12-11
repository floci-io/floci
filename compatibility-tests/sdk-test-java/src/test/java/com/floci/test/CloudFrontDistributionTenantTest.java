package com.floci.test;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acm.AcmClient;
import software.amazon.awssdk.services.acm.model.CertificateDetail;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.Aliases;
import software.amazon.awssdk.services.cloudfront.model.AssociateDistributionTenantWebAclResponse;
import software.amazon.awssdk.services.cloudfront.model.CreateDistributionTenantResponse;
import software.amazon.awssdk.services.cloudfront.model.DefaultCacheBehavior;
import software.amazon.awssdk.services.cloudfront.model.Distribution;
import software.amazon.awssdk.services.cloudfront.model.DistributionConfig;
import software.amazon.awssdk.services.cloudfront.model.DistributionResourceType;
import software.amazon.awssdk.services.cloudfront.model.DistributionTenantSummary;
import software.amazon.awssdk.services.cloudfront.model.DnsConfiguration;
import software.amazon.awssdk.services.cloudfront.model.DnsConfigurationStatus;
import software.amazon.awssdk.services.cloudfront.model.DomainConflict;
import software.amazon.awssdk.services.cloudfront.model.DomainItem;
import software.amazon.awssdk.services.cloudfront.model.EntityAlreadyExistsException;
import software.amazon.awssdk.services.cloudfront.model.EntityNotFoundException;
import software.amazon.awssdk.services.cloudfront.model.GetDistributionConfigResponse;
import software.amazon.awssdk.services.cloudfront.model.GetDistributionTenantByDomainResponse;
import software.amazon.awssdk.services.cloudfront.model.GetDistributionTenantResponse;
import software.amazon.awssdk.services.cloudfront.model.IllegalUpdateException;
import software.amazon.awssdk.services.cloudfront.model.InvalidArgumentException;
import software.amazon.awssdk.services.cloudfront.model.InvalidAssociationException;
import software.amazon.awssdk.services.cloudfront.model.InvalidIfMatchVersionException;
import software.amazon.awssdk.services.cloudfront.model.InvalidationSummary;
import software.amazon.awssdk.services.cloudfront.model.ListDomainConflictsResponse;
import software.amazon.awssdk.services.cloudfront.model.ManagedCertificateDetails;
import software.amazon.awssdk.services.cloudfront.model.ManagedCertificateRequest;
import software.amazon.awssdk.services.cloudfront.model.NoSuchDistributionException;
import software.amazon.awssdk.services.cloudfront.model.Origin;
import software.amazon.awssdk.services.cloudfront.model.Origins;
import software.amazon.awssdk.services.cloudfront.model.Parameter;
import software.amazon.awssdk.services.cloudfront.model.ParameterDefinition;
import software.amazon.awssdk.services.cloudfront.model.ParameterDefinitionSchema;
import software.amazon.awssdk.services.cloudfront.model.PreconditionFailedException;
import software.amazon.awssdk.services.cloudfront.model.ResourceNotDisabledException;
import software.amazon.awssdk.services.cloudfront.model.S3OriginConfig;
import software.amazon.awssdk.services.cloudfront.model.StringSchemaConfig;
import software.amazon.awssdk.services.cloudfront.model.TenantConfig;
import software.amazon.awssdk.services.cloudfront.model.ValidationTokenDetail;
import software.amazon.awssdk.services.cloudfront.model.ValidationTokenHost;
import software.amazon.awssdk.services.cloudfront.model.ViewerCertificate;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.Change;
import software.amazon.awssdk.services.route53.model.ChangeAction;
import software.amazon.awssdk.services.route53.model.RRType;
import software.amazon.awssdk.services.route53.model.ResourceRecord;
import software.amazon.awssdk.services.route53.model.ResourceRecordSet;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.wafv2.Wafv2Client;
import software.amazon.awssdk.services.wafv2.model.AllowAction;
import software.amazon.awssdk.services.wafv2.model.DefaultAction;
import software.amazon.awssdk.services.wafv2.model.Scope;
import software.amazon.awssdk.services.wafv2.model.VisibilityConfig;
import software.amazon.awssdk.services.wafv2.model.WebACLSummary;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class CloudFrontDistributionTenantTest {

    @Test
    void roundTripsDistributionTenantsWithTheAwsSdk() {
        String unique = TestFixtures.uniqueName();
        String name = "compat-tenant-" + unique;
        String domain = "compat-" + unique + ".example.com";

        try (CloudFrontClient cloudFront = TestFixtures.cloudFrontClient()) {
            String distributionId = cloudFront.createDistribution(request -> request
                            .distributionConfig(tenantOnlyConfig(unique)))
                    .distribution().id();
            String tenantId = null;
            try {
                CreateDistributionTenantResponse created = cloudFront.createDistributionTenant(request -> request
                        .distributionId(distributionId)
                        .name(name)
                        .domains(DomainItem.builder().domain(domain).build())
                        .parameters(Parameter.builder().name("origin_path").value("/compat").build()));
                tenantId = created.distributionTenant().id();
                String id = tenantId;
                assertTrue(id.startsWith("dt_"));
                assertTrue(created.distributionTenant().arn().endsWith(":distribution-tenant/" + id));
                assertTrue(created.distributionTenant().enabled());
                assertNotNull(created.distributionTenant().connectionGroupId());
                assertEquals("active", created.distributionTenant().domains().get(0).statusAsString());

                GetDistributionTenantResponse byId =
                        cloudFront.getDistributionTenant(request -> request.identifier(id));
                assertEquals(created.eTag(), byId.eTag());
                assertEquals(id, cloudFront.getDistributionTenant(request -> request.identifier(name))
                        .distributionTenant().id());
                assertEquals(id, cloudFront.getDistributionTenant(
                        request -> request.identifier(created.distributionTenant().arn()))
                        .distributionTenant().id());
                GetDistributionTenantByDomainResponse byDomain =
                        cloudFront.getDistributionTenantByDomain(request -> request.domain(domain));
                assertEquals(id, byDomain.distributionTenant().id());

                DistributionTenantSummary listed = cloudFront.listDistributionTenants(request -> request
                                .associationFilter(filter -> filter.distributionId(distributionId)))
                        .distributionTenantList().get(0);
                assertEquals(id, listed.id());
                assertEquals(created.eTag(), listed.eTag());

                assertThrows(EntityAlreadyExistsException.class, () -> cloudFront.createDistributionTenant(
                        request -> request.distributionId(distributionId).name(name)
                                .domains(DomainItem.builder().domain("other-" + unique + ".example.com").build())));
                assertThrows(InvalidIfMatchVersionException.class,
                        () -> cloudFront.updateDistributionTenant(request -> request.id(id).enabled(false)));
                assertThrows(PreconditionFailedException.class,
                        () -> cloudFront.updateDistributionTenant(request -> request
                                .id(id).ifMatch("E000000000000").enabled(false)));
                assertThrows(ResourceNotDisabledException.class,
                        () -> cloudFront.deleteDistributionTenant(request -> request
                                .id(id).ifMatch(created.eTag())));

                cloudFront.updateDistributionTenant(request -> request
                        .id(id).ifMatch(created.eTag()).enabled(false));
                GetDistributionTenantResponse updated =
                        cloudFront.getDistributionTenant(request -> request.identifier(id));
                assertFalse(updated.distributionTenant().enabled());

                cloudFront.deleteDistributionTenant(request -> request.id(id).ifMatch(updated.eTag()));
                tenantId = null;
                assertThrows(EntityNotFoundException.class,
                        () -> cloudFront.getDistributionTenant(request -> request.identifier(id)));
            } finally {
                disableAndDelete(cloudFront, tenantId);
                disableAndDeleteDistribution(cloudFront, distributionId);
            }
        }
    }

    @Test
    void associatesAWebAclWithATenantAndInvalidatesItsPathsWithTheAwsSdk() {
        assumeTrue(List.of("aws", "aws-cn", "aws-eusc").contains(TestFixtures.partition()),
                "the CLOUDFRONT web ACL scope exists only in the partitions that have CloudFront");
        String unique = TestFixtures.uniqueName();
        try (CloudFrontClient cloudFront = TestFixtures.cloudFrontClient();
             Wafv2Client waf = TestFixtures.wafv2Client()) {
            String aclName = "compat-tenant-acl-" + unique;
            WebACLSummary acl = waf.createWebACL(request -> request
                            .name(aclName).scope(Scope.CLOUDFRONT)
                            .defaultAction(DefaultAction.builder().allow(AllowAction.builder().build()).build())
                            .visibilityConfig(VisibilityConfig.builder().sampledRequestsEnabled(false)
                                    .cloudWatchMetricsEnabled(false).metricName("acl").build()))
                    .summary();
            String aclArn = acl.arn();
            String distributionId = cloudFront.createDistribution(request -> request
                            .distributionConfig(tenantOnlyConfig("extras-" + unique)))
                    .distribution().id();
            String tenantId = null;
            try {
                CreateDistributionTenantResponse created = cloudFront.createDistributionTenant(request -> request
                        .distributionId(distributionId)
                        .name("compat-extras-" + unique)
                        .domains(DomainItem.builder().domain("extras-" + unique + ".example.com").build()));
                tenantId = created.distributionTenant().id();
                String id = tenantId;

                AssociateDistributionTenantWebAclResponse associated = cloudFront.associateDistributionTenantWebACL(
                        request -> request.id(id).webACLArn(aclArn).ifMatch(created.eTag()));
                assertEquals(aclArn, associated.webACLArn());
                assertEquals(aclArn, cloudFront.getDistributionTenant(request -> request.identifier(id))
                        .distributionTenant().customizations().webAcl().arn());
                InvalidArgumentException missing = assertThrows(InvalidArgumentException.class,
                        () -> cloudFront.associateDistributionTenantWebACL(request -> request.id(id)
                                .ifMatch(associated.eTag()).webACLArn("arn:aws:wafv2:us-east-1:000000000000:"
                                        + "global/webacl/missing/00000000-0000-0000-0000-000000000000")));
                assertEquals("The specified web ACL isn't valid. Specify a web ACL that was previously validated "
                        + "and try again.", missing.awsErrorDetails().errorMessage());
                assertThrows(PreconditionFailedException.class, () -> cloudFront.disassociateDistributionTenantWebACL(
                        request -> request.id(id).ifMatch(created.eTag())));
                cloudFront.disassociateDistributionTenantWebACL(request -> request.id(id).ifMatch(associated.eTag()));
                assertNull(cloudFront.getDistributionTenant(request -> request.identifier(id))
                        .distributionTenant().customizations());

                String first = cloudFront.createInvalidationForDistributionTenant(request -> request.id(id)
                                .invalidationBatch(batch -> batch.callerReference("compat-a-" + unique)
                                        .paths(paths -> paths.quantity(1).items("/one/*"))))
                        .invalidation().id();
                String second = cloudFront.createInvalidationForDistributionTenant(request -> request.id(id)
                                .invalidationBatch(batch -> batch.callerReference("compat-b-" + unique)
                                        .paths(paths -> paths.quantity(1).items("/two/*"))))
                        .invalidation().id();
                assertEquals(first, cloudFront.createInvalidationForDistributionTenant(request -> request.id(id)
                                .invalidationBatch(batch -> batch.callerReference("compat-a-" + unique)
                                        .paths(paths -> paths.quantity(1).items("/one/*"))))
                        .invalidation().id());
                assertEquals(List.of("/one/*"), cloudFront.getInvalidationForDistributionTenant(request -> request
                                .distributionTenantId(id).id(first))
                        .invalidation().invalidationBatch().paths().items());
                assertEquals(List.of(second, first), cloudFront.listInvalidationsForDistributionTenant(
                                request -> request.id(id))
                        .invalidationList().items().stream().map(InvalidationSummary::id).toList());
            } finally {
                disableAndDelete(cloudFront, tenantId);
                disableAndDeleteDistribution(cloudFront, distributionId);
                waf.deleteWebACL(request -> request.name(aclName).scope(Scope.CLOUDFRONT).id(acl.id())
                        .lockToken(acl.lockToken()));
            }
        }
    }

    @Test
    void requestsAManagedCertificateForATenantWithTheAwsSdk() {
        String unique = TestFixtures.uniqueName();
        String domain = "managed-" + unique + ".example.com";
        try (CloudFrontClient cloudFront = TestFixtures.cloudFrontClient()) {
            String distributionId = cloudFront.createDistribution(request -> request
                            .distributionConfig(tenantOnlyConfig("managed-" + unique)))
                    .distribution().id();
            String tenantId = null;
            String certificateArn = null;
            try {
                tenantId = cloudFront.createDistributionTenant(request -> request
                                .distributionId(distributionId)
                                .name("compat-managed-" + unique)
                                .domains(DomainItem.builder().domain(domain).build())
                                .managedCertificateRequest(ManagedCertificateRequest.builder()
                                        .validationTokenHost(ValidationTokenHost.SELF_HOSTED).build()))
                        .distributionTenant().id();
                String id = tenantId;
                ManagedCertificateDetails details = cloudFront.getManagedCertificateDetails(request -> request
                        .identifier(id)).managedCertificateDetails();
                certificateArn = details.certificateArn();
                assertEquals(TestFixtures.globalRegion(), arnRegion(details.certificateArn()));
                CertificateDetail certificate;
                try (AcmClient acm = TestFixtures.acmClient(arnRegion(details.certificateArn()))) {
                    certificate = acm.describeCertificate(request -> request
                            .certificateArn(details.certificateArn())).certificate();
                }

                assertNotNull(details.certificateStatus());
                assertEquals(ValidationTokenHost.SELF_HOSTED, details.validationTokenHost());
                assertEquals(List.of(domain),
                        details.validationTokenDetails().stream().map(ValidationTokenDetail::domain).toList());
                assertTrue(details.validationTokenDetails().get(0).redirectFrom()
                        .startsWith("http://" + domain + "/.well-known/pki-validation/"));
                assertEquals("CLOUDFRONT", certificate.managedByAsString());
                assertEquals("HTTP", certificate.domainValidationOptions().get(0).validationMethodAsString());
                assertEquals(details.validationTokenDetails().get(0).redirectTo(),
                        certificate.domainValidationOptions().get(0).httpRedirect().redirectTo());
            } finally {
                disableAndDelete(cloudFront, tenantId);
                disableAndDeleteDistribution(cloudFront, distributionId);
                if (certificateArn != null) {
                    String arn = certificateArn;
                    try (AcmClient acm = TestFixtures.acmClient(arnRegion(arn))) {
                        acm.deleteCertificate(request -> request.certificateArn(arn));
                    }
                }
            }
        }
    }

    @Test
    void verifiesATenantsDnsConfigurationAgainstRoute53WithTheAwsSdk() {
        String unique = TestFixtures.uniqueName();
        String zone = "vdc-" + unique + ".example.com";
        String shop = "shop." + zone;
        String api = "api." + zone;
        String unzoned = "vdc-" + unique + ".unzoned.test";
        Deque<Runnable> teardown = new ArrayDeque<>();
        try (CloudFrontClient cloudFront = TestFixtures.cloudFrontClient();
             Route53Client route53 = TestFixtures.route53Client()) {
            try {
                String distributionId = cloudFront.createDistribution(request -> request
                                .distributionConfig(tenantOnlyConfig("vdc-" + unique)))
                        .distribution().id();
                teardown.push(() -> disableAndDeleteDistribution(cloudFront, distributionId));
                String zoneId = route53.createHostedZone(request -> request.name(zone)
                        .callerReference("vdc-" + unique)).hostedZone().id();
                teardown.push(() -> route53.deleteHostedZone(request -> request.id(zoneId)));
                String tenantId = cloudFront.createDistributionTenant(request -> request
                                .distributionId(distributionId)
                                .name("compat-vdc-" + unique)
                                .domains(DomainItem.builder().domain(shop).build(),
                                        DomainItem.builder().domain(api).build(),
                                        DomainItem.builder().domain(unzoned).build()))
                        .distributionTenant().id();
                teardown.push(() -> disableAndDelete(cloudFront, tenantId));
                String groupId = cloudFront.getDistributionTenant(request -> request.identifier(tenantId))
                        .distributionTenant().connectionGroupId();
                String routingEndpoint = cloudFront.getConnectionGroup(request -> request.identifier(groupId))
                        .connectionGroup().routingEndpoint();
                changeCname(route53, zoneId, ChangeAction.CREATE, shop, routingEndpoint);
                teardown.push(() -> changeCname(route53, zoneId, ChangeAction.DELETE, shop, routingEndpoint));

                List<DnsConfiguration> all = cloudFront.verifyDnsConfiguration(request -> request
                        .identifier(tenantId)).dnsConfigurationList();
                List<DnsConfiguration> one = cloudFront.verifyDnsConfiguration(request -> request
                        .identifier(tenantId).domain(api)).dnsConfigurationList();
                InvalidArgumentException notHeld = assertThrows(InvalidArgumentException.class,
                        () -> cloudFront.verifyDnsConfiguration(request -> request
                                .identifier(tenantId).domain("elsewhere-" + unique + ".example.com")));

                assertEquals(List.of(shop, api, unzoned), all.stream().map(DnsConfiguration::domain).toList());
                assertEquals(List.of(DnsConfigurationStatus.VALID_CONFIGURATION,
                                DnsConfigurationStatus.INVALID_CONFIGURATION,
                                DnsConfigurationStatus.UNKNOWN_CONFIGURATION),
                        all.stream().map(DnsConfiguration::status).toList());
                assertNull(all.get(0).reason());
                assertNotNull(all.get(2).reason());
                assertEquals(List.of(api), one.stream().map(DnsConfiguration::domain).toList());
                assertEquals("The specified domain name isn't associated with the distribution tenant. Specify "
                        + "another domain name and try again.", notHeld.awsErrorDetails().errorMessage());
            } finally {
                tearDown(teardown);
            }
        }
    }

    @Test
    void listsDomainConflictsWithTheAwsSdk() {
        String unique = TestFixtures.uniqueName();
        String zone = "ldc-" + unique + ".example.com";
        String shop = "shop." + zone;
        Deque<Runnable> teardown = new ArrayDeque<>();
        try (CloudFrontClient cloudFront = TestFixtures.cloudFrontClient()) {
            try {
                String distributionId = cloudFront.createDistribution(request -> request
                                .distributionConfig(tenantOnlyConfig("ldc-" + unique)))
                        .distribution().id();
                teardown.push(() -> disableAndDeleteDistribution(cloudFront, distributionId));
                CreateDistributionTenantResponse wildcardTenant = cloudFront.createDistributionTenant(request -> request
                        .distributionId(distributionId)
                        .name("compat-ldc-wild-" + unique)
                        .domains(DomainItem.builder().domain("*." + zone).build()));
                String wildcardId = wildcardTenant.distributionTenant().id();
                teardown.push(() -> disableAndDelete(cloudFront, wildcardId));
                String shopId = cloudFront.createDistributionTenant(request -> request
                                .distributionId(distributionId)
                                .name("compat-ldc-shop-" + unique)
                                .domains(DomainItem.builder().domain(shop).build())
                                .managedCertificateRequest(ManagedCertificateRequest.builder()
                                        .validationTokenHost(ValidationTokenHost.SELF_HOSTED).build()))
                        .distributionTenant().id();
                teardown.push(() -> disableAndDeleteWithItsCertificate(cloudFront, shopId));
                String account = wildcardTenant.distributionTenant().arn().split(":")[4];

                ListDomainConflictsResponse first = cloudFront.listDomainConflicts(request -> request.domain(shop)
                        .domainControlValidationResource(resource -> resource.distributionTenantId(shopId))
                        .maxItems(1));
                ListDomainConflictsResponse second = cloudFront.listDomainConflicts(request -> request.domain(shop)
                        .domainControlValidationResource(resource -> resource.distributionTenantId(shopId))
                        .marker(first.nextMarker()).maxItems(1));
                InvalidArgumentException uncertified = assertThrows(InvalidArgumentException.class,
                        () -> cloudFront.listDomainConflicts(request -> request.domain(shop)
                                .domainControlValidationResource(resource -> resource
                                        .distributionTenantId(wildcardId))));

                String hiddenAccount = "******" + account.substring(6);
                assertEquals(List.of(DomainConflict.builder().domain("*." + zone)
                        .resourceType(DistributionResourceType.DISTRIBUTION_TENANT)
                        .resourceId("*".repeat(15) + wildcardId.substring(15)).accountId(hiddenAccount).build()),
                        first.domainConflicts());
                assertEquals(List.of(DomainConflict.builder().domain(shop)
                        .resourceType(DistributionResourceType.DISTRIBUTION_TENANT)
                        .resourceId("*".repeat(15) + shopId.substring(15)).accountId(hiddenAccount).build()),
                        second.domainConflicts());
                assertNull(second.nextMarker());
                assertEquals("There must be at least one certificate in the distribution tenant or distribution, or "
                        + "there must be a managed certificate request", uncertified.awsErrorDetails().errorMessage());
            } finally {
                tearDown(teardown);
            }
        }
    }

    @Test
    void servesEachTenantDomainWithItsOwnParametersWithTheAwsSdk() throws IOException {
        assumeFalse(TestFixtures.isRealAws(), "the tenants' example.test domains reach only the emulator");
        String unique = TestFixtures.uniqueName();
        String acmeDomain = "acme-" + unique + ".example.test";
        String globexDomain = "globex-" + unique + ".example.test";
        Deque<Runnable> teardown = new ArrayDeque<>();
        try (CloudFrontClient cloudFront = TestFixtures.cloudFrontClient();
             S3Client s3 = TestFixtures.s3Client()) {
            try {
                createBucketWithObject(s3, teardown, "acme-" + unique, "basic/index.html", "ACME-BASIC-" + unique);
                createBucketWithObject(s3, teardown, "globex-" + unique, "dark/index.html", "GLOBEX-DARK-" + unique);
                Distribution distribution = cloudFront.createDistribution(request -> request
                        .distributionConfig(parameterizedConfig(unique))).distribution();
                teardown.push(() -> disableAndDeleteDistribution(cloudFront, distribution.id()));
                String acmeId = cloudFront.createDistributionTenant(request -> request
                                .distributionId(distribution.id())
                                .name("acme-" + unique)
                                .domains(DomainItem.builder().domain(acmeDomain).build())
                                .parameters(Parameter.builder().name("customer").value("acme").build()))
                        .distributionTenant().id();
                teardown.push(() -> disableAndDelete(cloudFront, acmeId));
                String globexId = cloudFront.createDistributionTenant(request -> request
                                .distributionId(distribution.id())
                                .name("globex-" + unique)
                                .domains(DomainItem.builder().domain(globexDomain).build())
                                .parameters(Parameter.builder().name("customer").value("globex").build(),
                                        Parameter.builder().name("theme").value("dark").build()))
                        .distributionTenant().id();
                teardown.push(() -> disableAndDelete(cloudFront, globexId));

                assertEquals("-", distribution.domainName());
                assertEquals("-", cloudFront.getDistribution(request -> request.id(distribution.id()))
                        .distribution().domainName());
                String acme = viewerGet(acmeDomain);
                assertTrue(acme.startsWith("200 ") && acme.contains("ACME-BASIC-" + unique), acme);
                String globex = viewerGet(globexDomain);
                assertTrue(globex.startsWith("200 ") && globex.contains("GLOBEX-DARK-" + unique), globex);

                String etag = cloudFront.getDistributionTenant(request -> request.identifier(acmeId)).eTag();
                cloudFront.updateDistributionTenant(request -> request.id(acmeId).ifMatch(etag).enabled(false));
                String disabled = viewerGet(acmeDomain);
                assertTrue(disabled.startsWith("404 "), disabled);
            } finally {
                tearDown(teardown);
            }
        }
    }

    @Test
    void holdsAMultiTenantDistributionToItsConfigRulesWithTheAwsSdk() {
        String unique = TestFixtures.uniqueName();
        Deque<Runnable> teardown = new ArrayDeque<>();
        try (CloudFrontClient cloudFront = TestFixtures.cloudFrontClient()) {
            try {
                InvalidArgumentException ipv6 = assertThrows(InvalidArgumentException.class,
                        () -> cloudFront.createDistribution(request -> request.distributionConfig(
                                tenantOnlyConfig(unique + "-ipv6").toBuilder().isIPV6Enabled(true).build())));
                DistributionConfig undefinedParameter = parameterizedConfig(unique + "-undefined").toBuilder()
                        .tenantConfig((TenantConfig) null).build();
                InvalidArgumentException undefined = assertThrows(InvalidArgumentException.class,
                        () -> cloudFront.createDistribution(request -> request.distributionConfig(undefinedParameter)));
                Distribution distribution = cloudFront.createDistribution(request -> request
                        .distributionConfig(parameterizedConfig(unique))).distribution();
                teardown.push(() -> disableAndDeleteDistribution(cloudFront, distribution.id()));
                GetDistributionConfigResponse stored = cloudFront.getDistributionConfig(request -> request
                        .id(distribution.id()));
                // Otherwise a valid direct config, so the mode change is the one thing refused.
                DistributionConfig direct = stored.distributionConfig().toBuilder()
                        .connectionMode("direct")
                        .tenantConfig((TenantConfig) null)
                        .origins(tenantOnlyConfig(unique).origins())
                        .priceClass("PriceClass_All")
                        .isIPV6Enabled(false)
                        .aliases(Aliases.builder().quantity(0).build())
                        .build();
                IllegalUpdateException modeChange = assertThrows(IllegalUpdateException.class,
                        () -> cloudFront.updateDistribution(request -> request.id(distribution.id())
                                .ifMatch(stored.eTag()).distributionConfig(direct)));
                InvalidArgumentException missing = assertThrows(InvalidArgumentException.class,
                        () -> cloudFront.createDistributionTenant(request -> request
                                .distributionId(distribution.id())
                                .name("bare-" + unique)
                                .domains(DomainItem.builder().domain("bare-" + unique + ".example.test").build())));
                Distribution disabled = cloudFront.createDistribution(request -> request.distributionConfig(
                        parameterizedConfig(unique + "-disabled").toBuilder().enabled(false).build())).distribution();
                teardown.push(() -> disableAndDeleteDistribution(cloudFront, disabled.id()));
                InvalidAssociationException toDisabled = assertThrows(InvalidAssociationException.class,
                        () -> cloudFront.createDistributionTenant(request -> request
                                .distributionId(disabled.id())
                                .name("parked-" + unique)
                                .domains(DomainItem.builder().domain("parked-" + unique + ".example.test").build())
                                .parameters(Parameter.builder().name("customer").value("acme").build())));

                assertEquals("You can't specify the IsIPV6Enabled field for a multi-tenant distribution.",
                        ipv6.awsErrorDetails().errorMessage());
                assertEquals("A parameter in the DistributionConfig doesn't exist in the ParameterDefinitions list. "
                        + "Remove the parameter and try again.", undefined.awsErrorDetails().errorMessage());
                assertEquals("You can't update the ConnectionMode field for this distribution.",
                        modeChange.awsErrorDetails().errorMessage());
                assertEquals("A parameter referenced in the multi-tenant distribution configuration is missing. "
                        + "Specify the parameter and try again.", missing.awsErrorDetails().errorMessage());
                assertEquals("The specified multi-tenant distribution is disabled.",
                        toDisabled.awsErrorDetails().errorMessage());
                assertNull(stored.distributionConfig().priceClass());
                assertNull(stored.distributionConfig().isIPV6Enabled());
                assertNull(stored.distributionConfig().aliases());
                assertEquals(stored.eTag(), cloudFront.getDistributionConfig(request -> request
                        .id(distribution.id())).eTag());
            } finally {
                tearDown(teardown);
            }
        }
    }

    /**
     * Runs each teardown step, newest first, whether or not an earlier one failed. A failing step is reported on
     * stderr rather than thrown, so the assertion that actually failed stays the headline.
     */
    private static void tearDown(Deque<Runnable> steps) {
        while (!steps.isEmpty()) {
            try {
                steps.pop().run();
            } catch (RuntimeException e) {
                System.err.println("CloudFrontDistributionTenantTest: teardown step failed: " + e);
            }
        }
    }

    /** Deletes a tenant and then the managed certificate it requested, which ACM refuses while the tenant exists. */
    private static void disableAndDeleteWithItsCertificate(CloudFrontClient cloudFront, String tenantId) {
        String certificateArn = cloudFront.getManagedCertificateDetails(request -> request.identifier(tenantId))
                .managedCertificateDetails().certificateArn();
        disableAndDelete(cloudFront, tenantId);
        try (AcmClient acm = TestFixtures.acmClient(arnRegion(certificateArn))) {
            acm.deleteCertificate(request -> request.certificateArn(certificateArn));
        }
    }

    /**
     * The region of a regional ARN. A certificate CloudFront requests lives in its partition's global region
     * ({@code us-east-1}, {@code cn-northwest-1}), not necessarily the region the suite signs for.
     */
    private static Region arnRegion(String arn) {
        return Region.of(arn.split(":")[3]);
    }

    private static void changeCname(Route53Client route53, String zoneId, ChangeAction action, String name,
                                    String target) {
        route53.changeResourceRecordSets(request -> request.hostedZoneId(zoneId).changeBatch(batch -> batch
                .changes(Change.builder().action(action).resourceRecordSet(ResourceRecordSet.builder()
                        .name(name).type(RRType.CNAME).ttl(60L)
                        .resourceRecords(ResourceRecord.builder().value(target).build()).build()).build())));
    }

    private static void createBucketWithObject(S3Client s3, Deque<Runnable> teardown, String bucket, String key,
                                               String body) {
        s3.createBucket(request -> request.bucket(bucket));
        teardown.push(() -> s3.deleteBucket(request -> request.bucket(bucket)));
        s3.putObject(request -> request.bucket(bucket).key(key).contentType("text/html"),
                RequestBody.fromString(body));
        teardown.push(() -> s3.deleteObject(request -> request.bucket(bucket).key(key)));
    }

    /**
     * The status code and body a viewer gets for {@code /} on {@code domain}, as {@code "200 <body>"}. The request goes
     * to the emulator over a plain socket, since java.net.http refuses to set a Host header of its own.
     */
    private static String viewerGet(String domain) throws IOException {
        URI endpoint = TestFixtures.endpoint();
        try (Socket socket = new Socket(endpoint.getHost(), endpoint.getPort() == -1 ? 80 : endpoint.getPort())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(("GET / HTTP/1.1\r\nHost: " + domain + "\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int status = response.indexOf(' ') + 1;
            return response.substring(status, status + 3) + " "
                    + response.substring(response.indexOf("\r\n\r\n") + 4);
        }
    }

    /**
     * A {@code tenant-only} distribution whose S3 origin is the bucket each tenant's {@code customer} names, under the
     * folder its {@code theme} names, {@code basic} by default.
     */
    private static DistributionConfig parameterizedConfig(String unique) {
        return DistributionConfig.builder()
                .callerReference("compat-tenant-serving-" + unique)
                .comment("multi-tenant serving")
                .enabled(true)
                .defaultRootObject("index.html")
                .origins(Origins.builder().quantity(1).items(Origin.builder()
                        .id("origin1")
                        .domainName("{{customer}}-" + unique + ".s3." + TestFixtures.region().id() + "."
                                + TestFixtures.dnsSuffix())
                        .originPath("/{{theme}}")
                        .s3OriginConfig(S3OriginConfig.builder().originAccessIdentity("").build())
                        .build()).build())
                .defaultCacheBehavior(DefaultCacheBehavior.builder()
                        .targetOriginId("origin1")
                        .viewerProtocolPolicy("allow-all")
                        .build())
                .viewerCertificate(ViewerCertificate.builder().cloudFrontDefaultCertificate(true).build())
                .connectionMode("tenant-only")
                .tenantConfig(TenantConfig.builder().parameterDefinitions(
                        stringParameter("customer", true, null),
                        stringParameter("theme", false, "basic")).build())
                .build();
    }

    private static ParameterDefinition stringParameter(String name, boolean required, String defaultValue) {
        return ParameterDefinition.builder()
                .name(name)
                .definition(ParameterDefinitionSchema.builder().stringSchema(StringSchemaConfig.builder()
                        .required(required).defaultValue(defaultValue).build()).build())
                .build();
    }

    private static DistributionConfig tenantOnlyConfig(String unique) {
        return DistributionConfig.builder()
                .callerReference("compat-tenant-config-" + unique)
                .comment("multi-tenant")
                .enabled(true)
                .origins(Origins.builder().quantity(1).items(Origin.builder()
                        .id("origin1")
                        .domainName("example-bucket.s3.us-east-1.amazonaws.com")
                        .s3OriginConfig(S3OriginConfig.builder().originAccessIdentity("").build())
                        .build()).build())
                .defaultCacheBehavior(DefaultCacheBehavior.builder()
                        .targetOriginId("origin1")
                        .viewerProtocolPolicy("redirect-to-https")
                        .build())
                .viewerCertificate(ViewerCertificate.builder().cloudFrontDefaultCertificate(true).build())
                .connectionMode("tenant-only")
                .build();
    }

    private static void disableAndDelete(CloudFrontClient cloudFront, String tenantId) {
        if (tenantId == null) {
            return;
        }
        try {
            String etag = cloudFront.getDistributionTenant(request -> request.identifier(tenantId)).eTag();
            cloudFront.updateDistributionTenant(request -> request.id(tenantId).ifMatch(etag).enabled(false));
            String freshEtag = cloudFront.getDistributionTenant(request -> request.identifier(tenantId)).eTag();
            cloudFront.deleteDistributionTenant(request -> request.id(tenantId).ifMatch(freshEtag));
        } catch (EntityNotFoundException ignored) {
            // teardown only: the emulator state is per-test, so a partially cleaned tenant cannot leak into another test
        }
    }

    private static void disableAndDeleteDistribution(CloudFrontClient cloudFront, String distributionId) {
        try {
            String etag = cloudFront.getDistribution(request -> request.id(distributionId)).eTag();
            cloudFront.updateDistribution(request -> request.id(distributionId).ifMatch(etag)
                    .distributionConfig(cloudFront.getDistributionConfig(byId -> byId.id(distributionId))
                            .distributionConfig().toBuilder().enabled(false).build()));
            String freshEtag = cloudFront.getDistribution(request -> request.id(distributionId)).eTag();
            cloudFront.deleteDistribution(request -> request.id(distributionId).ifMatch(freshEtag));
        } catch (NoSuchDistributionException ignored) {
            // teardown only: a distribution that is already gone has nothing left to clean up
        }
    }
}
