package com.floci.test;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.acm.AcmClient;
import software.amazon.awssdk.services.acm.model.CertificateDetail;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.AssociateDistributionTenantWebAclResponse;
import software.amazon.awssdk.services.cloudfront.model.CreateDistributionTenantResponse;
import software.amazon.awssdk.services.cloudfront.model.DefaultCacheBehavior;
import software.amazon.awssdk.services.cloudfront.model.DistributionConfig;
import software.amazon.awssdk.services.cloudfront.model.DistributionTenantSummary;
import software.amazon.awssdk.services.cloudfront.model.DomainItem;
import software.amazon.awssdk.services.cloudfront.model.EntityAlreadyExistsException;
import software.amazon.awssdk.services.cloudfront.model.EntityNotFoundException;
import software.amazon.awssdk.services.cloudfront.model.GetDistributionTenantByDomainResponse;
import software.amazon.awssdk.services.cloudfront.model.GetDistributionTenantResponse;
import software.amazon.awssdk.services.cloudfront.model.InvalidArgumentException;
import software.amazon.awssdk.services.cloudfront.model.InvalidIfMatchVersionException;
import software.amazon.awssdk.services.cloudfront.model.InvalidationSummary;
import software.amazon.awssdk.services.cloudfront.model.ManagedCertificateDetails;
import software.amazon.awssdk.services.cloudfront.model.ManagedCertificateRequest;
import software.amazon.awssdk.services.cloudfront.model.NoSuchDistributionException;
import software.amazon.awssdk.services.cloudfront.model.Origin;
import software.amazon.awssdk.services.cloudfront.model.Origins;
import software.amazon.awssdk.services.cloudfront.model.Parameter;
import software.amazon.awssdk.services.cloudfront.model.PreconditionFailedException;
import software.amazon.awssdk.services.cloudfront.model.ResourceNotDisabledException;
import software.amazon.awssdk.services.cloudfront.model.S3OriginConfig;
import software.amazon.awssdk.services.cloudfront.model.ValidationTokenDetail;
import software.amazon.awssdk.services.cloudfront.model.ValidationTokenHost;
import software.amazon.awssdk.services.cloudfront.model.ViewerCertificate;
import software.amazon.awssdk.services.wafv2.Wafv2Client;
import software.amazon.awssdk.services.wafv2.model.AllowAction;
import software.amazon.awssdk.services.wafv2.model.DefaultAction;
import software.amazon.awssdk.services.wafv2.model.Scope;
import software.amazon.awssdk.services.wafv2.model.VisibilityConfig;
import software.amazon.awssdk.services.wafv2.model.WebACLSummary;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        try (CloudFrontClient cloudFront = TestFixtures.cloudFrontClient();
             AcmClient acm = TestFixtures.acmClient()) {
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
                CertificateDetail certificate = acm.describeCertificate(request -> request
                        .certificateArn(details.certificateArn())).certificate();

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
                    acm.deleteCertificate(request -> request.certificateArn(arn));
                }
            }
        }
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
