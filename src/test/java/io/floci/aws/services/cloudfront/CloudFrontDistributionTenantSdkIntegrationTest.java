package io.floci.aws.services.cloudfront;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acm.AcmClient;
import software.amazon.awssdk.services.acm.model.CertificateDetail;
import software.amazon.awssdk.services.acm.model.DomainValidation;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.AssociateDistributionTenantWebAclResponse;
import software.amazon.awssdk.services.cloudfront.model.CannotDeleteEntityWhileInUseException;
import software.amazon.awssdk.services.cloudfront.model.Certificate;
import software.amazon.awssdk.services.cloudfront.model.CertificateTransparencyLoggingPreference;
import software.amazon.awssdk.services.cloudfront.model.CreateConnectionGroupResponse;
import software.amazon.awssdk.services.cloudfront.model.CreateDistributionResponse;
import software.amazon.awssdk.services.cloudfront.model.CreateDistributionTenantResponse;
import software.amazon.awssdk.services.cloudfront.model.CreateInvalidationForDistributionTenantResponse;
import software.amazon.awssdk.services.cloudfront.model.Customizations;
import software.amazon.awssdk.services.cloudfront.model.DefaultCacheBehavior;
import software.amazon.awssdk.services.cloudfront.model.DisassociateDistributionTenantWebAclResponse;
import software.amazon.awssdk.services.cloudfront.model.DistributionConfig;
import software.amazon.awssdk.services.cloudfront.model.DistributionResourceType;
import software.amazon.awssdk.services.cloudfront.model.DistributionTenant;
import software.amazon.awssdk.services.cloudfront.model.DistributionTenantSummary;
import software.amazon.awssdk.services.cloudfront.model.DnsConfiguration;
import software.amazon.awssdk.services.cloudfront.model.DnsConfigurationStatus;
import software.amazon.awssdk.services.cloudfront.model.DomainConflict;
import software.amazon.awssdk.services.cloudfront.model.DomainItem;
import software.amazon.awssdk.services.cloudfront.model.EntityAlreadyExistsException;
import software.amazon.awssdk.services.cloudfront.model.EntityNotFoundException;
import software.amazon.awssdk.services.cloudfront.model.GeoRestrictionCustomization;
import software.amazon.awssdk.services.cloudfront.model.GetDistributionTenantByDomainResponse;
import software.amazon.awssdk.services.cloudfront.model.GetDistributionTenantResponse;
import software.amazon.awssdk.services.cloudfront.model.InvalidIfMatchVersionException;
import software.amazon.awssdk.services.cloudfront.model.InvalidationSummary;
import software.amazon.awssdk.services.cloudfront.model.ListDistributionTenantsResponse;
import software.amazon.awssdk.services.cloudfront.model.ListDomainConflictsResponse;
import software.amazon.awssdk.services.cloudfront.model.ManagedCertificateDetails;
import software.amazon.awssdk.services.cloudfront.model.ManagedCertificateRequest;
import software.amazon.awssdk.services.cloudfront.model.ManagedCertificateStatus;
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
import software.amazon.awssdk.services.cloudfront.model.Tag;
import software.amazon.awssdk.services.cloudfront.model.Tags;
import software.amazon.awssdk.services.cloudfront.model.TenantConfig;
import software.amazon.awssdk.services.cloudfront.model.UpdateDistributionTenantResponse;
import software.amazon.awssdk.services.cloudfront.model.ValidationTokenDetail;
import software.amazon.awssdk.services.cloudfront.model.ValidationTokenHost;
import software.amazon.awssdk.services.cloudfront.model.ViewerCertificate;
import software.amazon.awssdk.services.cloudfront.model.WebAclCustomization;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.Change;
import software.amazon.awssdk.services.route53.model.ChangeAction;
import software.amazon.awssdk.services.route53.model.RRType;
import software.amazon.awssdk.services.route53.model.ResourceRecord;
import software.amazon.awssdk.services.route53.model.ResourceRecordSet;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The distribution tenant management plane, validated with the real CloudFront SDK: every
 * operation, the identifier forms Get accepts, the If-Match guarded writes and the modeled errors.
 */
@QuarkusTest
class CloudFrontDistributionTenantSdkIntegrationTest {

    private static final String CLOUDFRONT_NS = "http://cloudfront.amazonaws.com/doc/2020-05-31/";

    @TestHTTPResource("/")
    URI endpoint;

    /** What a test registers here is deleted after it, each step whether or not an earlier one failed. */
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** The web ACLs a test made, deleted after it whatever its outcome. */
    private final List<CreatedWebAcl> webAcls = new ArrayList<>();

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void deleteWebAcls() {
        for (CreatedWebAcl acl : webAcls) {
            RestAssuredJsonUtils.awsAction("AWSWAF_20190729", "DeleteWebACL", "{\"Name\":\"" + acl.name()
                            + "\",\"Scope\":\"" + acl.scope() + "\",\"Id\":\"" + acl.id() + "\",\"LockToken\":\""
                            + acl.lockToken() + "\"}")
                    .then().statusCode(200);
        }
        webAcls.clear();
    }

    @Test
    void aTenantRoundTripsEveryMemberAndIsReadableByIdNameArnAndDomain() {
        try (CloudFrontClient client = client()) {
            String distributionId = createDistribution(client, "tenant-only");
            String stamp = stamp();
            String domain = "acme-" + stamp + ".example.com";
            String aclArn = webAcl("acme-" + stamp, "CLOUDFRONT");
            CreateDistributionTenantResponse created = client.createDistributionTenant(request -> request
                    .distributionId(distributionId)
                    .name("tenant-" + stamp)
                    .domains(DomainItem.builder().domain(domain).build())
                    .tags(Tags.builder().items(Tag.builder().key("env").value("test").build()).build())
                    .customizations(Customizations.builder()
                            .webAcl(WebAclCustomization.builder().action("override")
                                    .arn(aclArn).build())
                            .certificate(Certificate.builder()
                                    .arn("arn:aws:acm:us-east-1:000000000000:certificate/abc").build())
                            .geoRestrictions(GeoRestrictionCustomization.builder()
                                    .restrictionType("whitelist").locations("US", "CA").build())
                            .build())
                    .parameters(Parameter.builder().name("origin_path").value("/acme").build()));
            DistributionTenant tenant = created.distributionTenant();
            try {
                assertEquals(201, created.sdkHttpResponse().statusCode());
                assertTrue(tenant.id().startsWith("dt_"));
                assertTrue(tenant.arn().endsWith(":distribution-tenant/" + tenant.id()));
                assertEquals(distributionId, tenant.distributionId());
                assertTrue(tenant.enabled());
                assertEquals("Deployed", tenant.status());
                assertNotNull(tenant.connectionGroupId());
                assertNotNull(tenant.createdTime());
                assertNotNull(tenant.lastModifiedTime());
                assertEquals(1, tenant.domains().size());
                assertEquals(domain, tenant.domains().getFirst().domain());
                assertEquals("active", tenant.domains().getFirst().statusAsString());
                assertEquals("env", tenant.tags().items().getFirst().key());
                assertEquals("override", tenant.customizations().webAcl().actionAsString());
                assertEquals("arn:aws:acm:us-east-1:000000000000:certificate/abc",
                        tenant.customizations().certificate().arn());
                assertEquals("whitelist", tenant.customizations().geoRestrictions().restrictionTypeAsString());
                assertEquals(List.of("US", "CA"), tenant.customizations().geoRestrictions().locations());
                assertEquals("origin_path", tenant.parameters().getFirst().name());
                assertEquals("/acme", tenant.parameters().getFirst().value());

                GetDistributionTenantResponse byId =
                        client.getDistributionTenant(request -> request.identifier(tenant.id()));
                assertEquals(tenant.id(), byId.distributionTenant().id());
                assertEquals(created.eTag(), byId.eTag());
                assertEquals(tenant.id(), client.getDistributionTenant(
                        request -> request.identifier(tenant.name())).distributionTenant().id());
                assertEquals(tenant.id(), client.getDistributionTenant(
                        request -> request.identifier(tenant.arn())).distributionTenant().id());
                GetDistributionTenantByDomainResponse byDomain = client.getDistributionTenantByDomain(
                        request -> request.domain(domain));
                assertEquals(tenant.id(), byDomain.distributionTenant().id());
                assertEquals(created.eTag(), byDomain.eTag());

                assertAwsError("EntityNotFound", 404,
                        () -> client.getDistributionTenant(request -> request.identifier("dt_doesnotexist")));
                assertAwsError("EntityNotFound", 404,
                        () -> client.getDistributionTenantByDomain(request -> request.domain("none.example.com")));
            } finally {
                disableAndDelete(client, tenant.id());
                disableAndDeleteDistribution(client, distributionId);
            }
        }
    }

    @Test
    void createRefusalsCarryTheirModeledErrors() {
        try (CloudFrontClient client = client()) {
            String tenantOnly = createDistribution(client, "tenant-only");
            String direct = createDistribution(client, "direct");
            String stamp = stamp();
            String name = "tenant-" + stamp;
            String domain = "dup-" + stamp + ".example.com";
            CreateDistributionTenantResponse created = client.createDistributionTenant(request -> request
                    .distributionId(tenantOnly).name(name).domains(DomainItem.builder().domain(domain).build()));
            try {
                assertAwsError("EntityNotFound", 404, () -> client.createDistributionTenant(request -> request
                        .distributionId("EMISSING0000").name("tenant-m-" + stamp)
                        .domains(DomainItem.builder().domain("m-" + stamp + ".example.com").build())));
                assertAwsError("InvalidArgument", 400, () -> client.createDistributionTenant(request -> request
                        .distributionId(direct).name("tenant-d-" + stamp)
                        .domains(DomainItem.builder().domain("d-" + stamp + ".example.com").build())));
                assertAwsError("EntityNotFound", 404, () -> client.createDistributionTenant(request -> request
                        .distributionId(tenantOnly).name("tenant-g-" + stamp).connectionGroupId("cg_missing")
                        .domains(DomainItem.builder().domain("g-" + stamp + ".example.com").build())));
                assertAwsError("EntityAlreadyExists", 409, () -> client.createDistributionTenant(request -> request
                        .distributionId(tenantOnly).name(name)
                        .domains(DomainItem.builder().domain("n-" + stamp + ".example.com").build())));
                assertAwsError("CNAMEAlreadyExists", 409, () -> client.createDistributionTenant(request -> request
                        .distributionId(tenantOnly).name("tenant-c-" + stamp)
                        .domains(DomainItem.builder().domain(domain).build())));
                assertAwsError("InvalidArgument", 400, () -> client.createDistributionTenant(request -> request
                        .distributionId(tenantOnly).name("tenant-e-" + stamp)));
            } finally {
                disableAndDelete(client, created.distributionTenant().id());
                disableAndDeleteDistribution(client, tenantOnly);
                disableAndDeleteDistribution(client, direct);
            }
        }
    }

    @Test
    void ifMatchGuardedWritesRotateTheEtagAndDeleteNeedsADisabledTenant() {
        try (CloudFrontClient client = client()) {
            String distributionId = createDistribution(client, "tenant-only");
            String stamp = stamp();
            CreateDistributionTenantResponse created = client.createDistributionTenant(request -> request
                    .distributionId(distributionId).name("tenant-" + stamp)
                    .domains(DomainItem.builder().domain("w-" + stamp + ".example.com").build()));
            String id = created.distributionTenant().id();
            try {
                assertAwsError("InvalidIfMatchVersion", 400,
                        () -> client.updateDistributionTenant(request -> request.id(id).enabled(false)));
                assertAwsError("PreconditionFailed", 412, () -> client.updateDistributionTenant(request -> request
                        .id(id).ifMatch("E000000000000").enabled(false)));
                assertAwsError("InvalidIfMatchVersion", 400,
                        () -> client.deleteDistributionTenant(request -> request.id(id)));
                assertAwsError("ResourceNotDisabled", 409, () -> client.deleteDistributionTenant(request -> request
                        .id(id).ifMatch(created.eTag())));

                String newDomain = "w2-" + stamp + ".example.com";
                UpdateDistributionTenantResponse updated = client.updateDistributionTenant(request -> request.id(id).ifMatch(created.eTag())
                        .enabled(false)
                        .domains(DomainItem.builder().domain(newDomain).build())
                        .parameters(Parameter.builder().name("k").value("v").build()));
                assertFalse(updated.distributionTenant().enabled());
                assertEquals(newDomain, updated.distributionTenant().domains().getFirst().domain());
                assertEquals("v", updated.distributionTenant().parameters().getFirst().value());
                assertNotEquals(created.eTag(), updated.eTag());
                assertAwsError("PreconditionFailed", 412, () -> client.updateDistributionTenant(request -> request
                        .id(id).ifMatch(created.eTag()).enabled(true)));

                client.deleteDistributionTenant(request -> request.id(id).ifMatch(updated.eTag()));
                assertAwsError("EntityNotFound", 404,
                        () -> client.getDistributionTenant(request -> request.identifier(id)));
                assertAwsError("EntityNotFound", 404, () -> client.deleteDistributionTenant(request -> request
                        .id(id).ifMatch(updated.eTag())));
            } finally {
                disableAndDelete(client, id);
                disableAndDeleteDistribution(client, distributionId);
            }
        }
    }

    @Test
    void listingFiltersByAssociationAndCustomizationAndPages() {
        try (CloudFrontClient client = client()) {
            String first = createDistribution(client, "tenant-only");
            String second = createDistribution(client, "tenant-only");
            String stamp = stamp();
            String aclArn = webAcl("list-" + stamp, "CLOUDFRONT");
            String certArn = "arn:aws:acm:us-east-1:000000000000:certificate/" + stamp;
            CreateDistributionTenantResponse a = client.createDistributionTenant(request -> request
                    .distributionId(first).name("list-a-" + stamp)
                    .domains(DomainItem.builder().domain("la-" + stamp + ".example.com").build())
                    .customizations(Customizations.builder().webAcl(
                            WebAclCustomization.builder().action("override").arn(aclArn).build()).build()));
            CreateDistributionTenantResponse b = client.createDistributionTenant(request -> request
                    .distributionId(first).name("list-b-" + stamp)
                    .domains(DomainItem.builder().domain("lb-" + stamp + ".example.com").build())
                    .customizations(Customizations.builder().certificate(
                            Certificate.builder().arn(certArn).build()).build()));
            CreateDistributionTenantResponse c = client.createDistributionTenant(request -> request
                    .distributionId(second).name("list-c-" + stamp)
                    .domains(DomainItem.builder().domain("lc-" + stamp + ".example.com").build()));
            try {
                List<String> onFirst = client.listDistributionTenants(request -> request
                                .associationFilter(filter -> filter.distributionId(first)))
                        .distributionTenantList().stream().map(DistributionTenantSummary::name).toList();
                assertEquals(List.of("list-a-" + stamp, "list-b-" + stamp), onFirst);

                String groupId = c.distributionTenant().connectionGroupId();
                assertTrue(client.listDistributionTenants(request -> request
                                .associationFilter(filter -> filter.connectionGroupId(groupId)))
                        .distributionTenantList().stream().anyMatch(t -> t.id().equals(c.distributionTenant().id())));

                ListDistributionTenantsResponse page = client.listDistributionTenants(request -> request
                        .associationFilter(filter -> filter.distributionId(first)).maxItems(1));
                assertEquals(1, page.distributionTenantList().size());
                assertEquals("list-a-" + stamp, page.nextMarker());
                DistributionTenantSummary summary = page.distributionTenantList().getFirst();
                assertEquals(a.eTag(), summary.eTag());
                assertEquals("override", summary.customizations().webAcl().actionAsString());
                assertEquals("active", summary.domains().getFirst().statusAsString());

                assertEquals(List.of("list-a-" + stamp), client.listDistributionTenantsByCustomization(
                                request -> request.webACLArn(aclArn))
                        .distributionTenantList().stream().map(DistributionTenantSummary::name).toList());
                assertEquals(List.of("list-b-" + stamp), client.listDistributionTenantsByCustomization(
                                request -> request.certificateArn(certArn))
                        .distributionTenantList().stream().map(DistributionTenantSummary::name).toList());
                assertAwsError("InvalidArgument", 400,
                        () -> client.listDistributionTenantsByCustomization(request -> request.maxItems(5)));
            } finally {
                disableAndDelete(client, a.distributionTenant().id());
                disableAndDelete(client, b.distributionTenant().id());
                disableAndDelete(client, c.distributionTenant().id());
                disableAndDeleteDistribution(client, first);
                disableAndDeleteDistribution(client, second);
            }
        }
    }

    @Test
    void aConnectionGroupWithATenantCannotBeDeleted() {
        try (CloudFrontClient client = client()) {
            String distributionId = createDistribution(client, "tenant-only");
            String stamp = stamp();
            CreateConnectionGroupResponse group = client.createConnectionGroup(request -> request.name("cg-tenant-" + stamp).enabled(false));
            String groupId = group.connectionGroup().id();
            String tenantId = client.createDistributionTenant(request -> request
                            .distributionId(distributionId).name("tenant-" + stamp).connectionGroupId(groupId)
                            .domains(DomainItem.builder().domain("cg-" + stamp + ".example.com").build()))
                    .distributionTenant().id();
            try {
                assertAwsError("CannotDeleteEntityWhileInUse", 409, () -> client.deleteConnectionGroup(
                        request -> request.id(groupId).ifMatch(group.eTag())));
                disableAndDelete(client, tenantId);
                client.deleteConnectionGroup(request -> request.id(groupId).ifMatch(group.eTag()));
            } finally {
                disableAndDelete(client, tenantId);
                disableAndDeleteDistribution(client, distributionId);
            }
        }
    }

    @Test
    void aTenantArnNamesTheAccountOfTheRequest() {
        try (CloudFrontClient client = AwsTestClients.create(CloudFrontClient.builder(), "111122223333",
                Region.US_EAST_1, endpoint)) {
            String distributionId = createDistribution(client, "tenant-only");
            String stamp = stamp();
            DistributionTenant tenant = client.createDistributionTenant(request -> request
                    .distributionId(distributionId).name("acct-" + stamp)
                    .domains(DomainItem.builder().domain("acct-" + stamp + ".example.com").build()))
                    .distributionTenant();
            try {
                assertTrue(tenant.arn().contains("::111122223333:distribution-tenant/" + tenant.id()),
                        tenant.arn());
            } finally {
                disableAndDelete(client, tenant.id());
                disableAndDeleteDistribution(client, distributionId);
            }
        }
    }

    @Test
    void aParameterWithoutANameIsRefusedOnTheWire() {
        try (CloudFrontClient client = client()) {
            String distributionId = createDistribution(client, "tenant-only");
            String stamp = stamp();
            DistributionTenant tenant = client.createDistributionTenant(request -> request
                    .distributionId(distributionId).name("noname-" + stamp)
                    .domains(DomainItem.builder().domain("noname-" + stamp + ".example.com").build()))
                    .distributionTenant();
            try {
                String create = "<CreateDistributionTenantRequest xmlns=\"" + CLOUDFRONT_NS + "\">"
                        + "<DistributionId>" + distributionId + "</DistributionId><Name>raw-" + stamp + "</Name>"
                        + "<Domains><DomainItem><Domain>raw-" + stamp + ".example.com</Domain></DomainItem></Domains>"
                        + "<Parameters><Parameter><Value>x</Value></Parameter></Parameters>"
                        + "</CreateDistributionTenantRequest>";
                given().contentType("application/xml").body(create)
                        .when().post(endpoint + "2020-05-31/distribution-tenant")
                        .then().statusCode(400).body(containsString("InvalidArgument"));

                String update = "<UpdateDistributionTenantRequest xmlns=\"" + CLOUDFRONT_NS + "\">"
                        + "<Parameters><Parameter><Name></Name><Value>x</Value></Parameter></Parameters>"
                        + "</UpdateDistributionTenantRequest>";
                String etag = client.getDistributionTenant(request -> request.identifier(tenant.id())).eTag();
                given().contentType("application/xml").header("If-Match", etag).body(update)
                        .when().put(endpoint + "2020-05-31/distribution-tenant/" + tenant.id())
                        .then().statusCode(400).body(containsString("InvalidArgument"));
            } finally {
                disableAndDelete(client, tenant.id());
                disableAndDeleteDistribution(client, distributionId);
            }
        }
    }

    @Test
    void aDistributionPreservesTenantParameterDefinitionsOnCreateAndRead() {
        try (CloudFrontClient client = client()) {
            TenantConfig tenantConfig = TenantConfig.builder()
                    .parameterDefinitions(
                            ParameterDefinition.builder()
                                    .name("tenantDomain")
                                    .definition(ParameterDefinitionSchema.builder()
                                            .stringSchema(StringSchemaConfig.builder()
                                                    .required(true)
                                                    .build())
                                            .build())
                                    .build(),
                            ParameterDefinition.builder()
                                    .name("tier")
                                    .definition(ParameterDefinitionSchema.builder()
                                            .stringSchema(StringSchemaConfig.builder()
                                                    .required(false)
                                                    .defaultValue(" standard ")
                                                    .comment(" Tenant service tier ")
                                                    .build())
                                            .build())
                                    .build())
                    .build();
            CreateDistributionResponse created =
                    createDistribution(client, "tenant-only", tenantConfig);
            String distributionId = created.distribution().id();
            try {
                assertTenantParameterDefinitions(
                        created.distribution().distributionConfig().tenantConfig());
                assertTenantParameterDefinitions(client.getDistribution(
                        request -> request.id(distributionId)).distribution().distributionConfig().tenantConfig());
                assertTenantParameterDefinitions(client.getDistributionConfig(
                        request -> request.id(distributionId)).distributionConfig().tenantConfig());
            } finally {
                disableAndDeleteDistribution(client, distributionId);
            }
        }
    }

    @Test
    void tenantTagsFollowTheCloudFrontTagApi() {
        try (CloudFrontClient client = client()) {
            String distributionId = createDistribution(client, "tenant-only");
            String stamp = stamp();
            DistributionTenant tenant = client.createDistributionTenant(request -> request
                    .distributionId(distributionId).name("tag-" + stamp)
                    .domains(DomainItem.builder().domain("t-" + stamp + ".example.com").build())
                    .tags(Tags.builder().items(Tag.builder().key("a").value("1").build()).build()))
                    .distributionTenant();
            try {
                client.tagResource(request -> request.resource(tenant.arn())
                        .tags(Tags.builder().items(Tag.builder().key("b").value("2").build()).build()));
                assertEquals(2, client.listTagsForResource(request -> request.resource(tenant.arn()))
                        .tags().items().size());
                client.untagResource(request -> request.resource(tenant.arn())
                        .tagKeys(keys -> keys.items("a")));
                assertEquals("b", client.listTagsForResource(request -> request.resource(tenant.arn()))
                        .tags().items().getFirst().key());
                assertEquals("b", client.getDistributionTenant(request -> request.identifier(tenant.id()))
                        .distributionTenant().tags().items().getFirst().key());
            } finally {
                disableAndDelete(client, tenant.id());
                disableAndDeleteDistribution(client, distributionId);
            }
        }
    }

    @Test
    void aSelfHostedManagedCertificateIsAnHttpValidatedAcmCertificateTheTenantReports() {
        try (CloudFrontClient client = client();
             AcmClient acm = AwsTestClients.create(AcmClient.builder(), "000000000000", Region.US_EAST_1, endpoint)) {
            String distributionId = createDistribution(client, "tenant-only");
            String stamp = stamp();
            String www = "www.mc-" + stamp + ".example.com";
            String shop = "shop.mc-" + stamp + ".example.com";
            DistributionTenant tenant = client.createDistributionTenant(request -> request
                    .distributionId(distributionId).name("managed-" + stamp)
                    .domains(DomainItem.builder().domain(www).build(), DomainItem.builder().domain(shop).build())
                    .managedCertificateRequest(ManagedCertificateRequest.builder()
                            .validationTokenHost(ValidationTokenHost.SELF_HOSTED)
                            .primaryDomainName(shop)
                            .certificateTransparencyLoggingPreference(CertificateTransparencyLoggingPreference.DISABLED)
                            .build()))
                    .distributionTenant();
            String tenantId = tenant.id();
            List<String> certificates = new ArrayList<>();
            try {
                ManagedCertificateDetails details = client.getManagedCertificateDetails(request -> request
                        .identifier(tenantId)).managedCertificateDetails();
                certificates.add(details.certificateArn());
                CertificateDetail certificate = acm.describeCertificate(request -> request
                        .certificateArn(details.certificateArn())).certificate();
                DomainValidation validation = certificate.domainValidationOptions().get(1);
                ValidationTokenDetail token = details.validationTokenDetails().get(1);

                assertEquals(ManagedCertificateStatus.ISSUED, details.certificateStatus());
                assertEquals(ValidationTokenHost.SELF_HOSTED, details.validationTokenHost());
                assertEquals(List.of(shop, www),
                        details.validationTokenDetails().stream().map(ValidationTokenDetail::domain).toList());
                assertEquals("CLOUDFRONT", certificate.managedByAsString());
                assertEquals(shop, certificate.domainName());
                assertEquals(List.of(shop, www), certificate.subjectAlternativeNames());
                assertEquals("DISABLED", certificate.options().certificateTransparencyLoggingPreferenceAsString());
                assertEquals("HTTP", validation.validationMethodAsString());
                assertEquals(www, token.domain());
                assertEquals(token.redirectFrom(), validation.httpRedirect().redirectFrom());
                assertEquals(token.redirectTo(), validation.httpRedirect().redirectTo());
                assertEquals("active", client.getDistributionTenant(request -> request.identifier(tenantId))
                        .distributionTenant().domains().getFirst().statusAsString());
                assertEquals(List.of(tenant.arn()), certificate.inUseBy());
                assertAwsError("ResourceInUseException", 400,
                        () -> acm.deleteCertificate(request -> request.certificateArn(details.certificateArn())));
            } finally {
                disableAndDelete(client, tenantId);
                disableAndDeleteDistribution(client, distributionId);
                certificates.forEach(arn -> acm.deleteCertificate(request -> request.certificateArn(arn)));
            }
        }
    }

    @Test
    void aCloudFrontHostedManagedCertificateNeedsTheDomainsPointingAtTheConnectionGroup() {
        try (CloudFrontClient client = client();
             Route53Client route53 = AwsTestClients.create(Route53Client.builder(), "000000000000", Region.US_EAST_1,
                     endpoint)) {
            String distributionId = createDistribution(client, "tenant-only");
            String stamp = stamp();
            String zone = "mc-" + stamp + ".example.com";
            String shop = "shop." + zone;
            CreateConnectionGroupResponse group = client.createConnectionGroup(request -> request
                    .name("cg-mc-" + stamp).enabled(false));
            String groupId = group.connectionGroup().id();
            String routingEndpoint = group.connectionGroup().routingEndpoint();
            String zoneId = route53.createHostedZone(request -> request.name(zone).callerReference("mc-" + stamp))
                    .hostedZone().id();
            ManagedCertificateRequest cloudFront = ManagedCertificateRequest.builder()
                    .validationTokenHost(ValidationTokenHost.CLOUDFRONT).build();
            List<String> tenants = new ArrayList<>();
            boolean pointed = false;
            try {
                AwsServiceException refused = assertAwsError("InvalidArgument", 400,
                        () -> client.createDistributionTenant(request -> request
                                .distributionId(distributionId).name("unpointed-" + stamp).connectionGroupId(groupId)
                                .domains(DomainItem.builder().domain(shop).build())
                                .managedCertificateRequest(cloudFront)));
                pointAt(route53, zoneId, ChangeAction.CREATE, shop, zone, routingEndpoint);
                pointed = true;
                tenants.add(client.createDistributionTenant(request -> request
                                .distributionId(distributionId).name("pointed-" + stamp).connectionGroupId(groupId)
                                .domains(DomainItem.builder().domain(shop).build(),
                                        DomainItem.builder().domain(zone).build())
                                .managedCertificateRequest(cloudFront))
                        .distributionTenant().id());

                assertEquals("The provided Domain Name is not valid. Could not verify Domain Name ownership. It may "
                        + "not be pointing to a valid CloudFront resource.", refused.awsErrorDetails().errorMessage());
                assertEquals(ValidationTokenHost.CLOUDFRONT, client.getManagedCertificateDetails(request -> request
                        .identifier(tenants.getFirst())).managedCertificateDetails().validationTokenHost());
            } finally {
                tenants.forEach(id -> disableAndDelete(client, id));
                if (pointed) {
                    pointAt(route53, zoneId, ChangeAction.DELETE, shop, zone, routingEndpoint);
                }
                route53.deleteHostedZone(request -> request.id(zoneId));
                client.deleteConnectionGroup(request -> request.id(groupId).ifMatch(group.eTag()));
                disableAndDeleteDistribution(client, distributionId);
            }
        }
    }

    @Test
    void verifyDnsConfigurationReadsWhereEachTenantDomainPointsInRoute53() {
        CloudFrontClient client = client();
        Route53Client route53 = AwsTestClients.create(Route53Client.builder(), "000000000000", Region.US_EAST_1,
                endpoint);
        cleanup.register(client::close);
        cleanup.register(route53::close);
        String distributionId = createDistribution(client, "tenant-only");
        cleanup.register(() -> disableAndDeleteDistribution(client, distributionId));
        String stamp = stamp();
        String zone = "vdc-" + stamp + ".example.com";
        String shop = "shop." + zone;
        String api = "api." + zone;
        String unzoned = "vdc-" + stamp + ".unzoned.test";
        CreateConnectionGroupResponse group = client.createConnectionGroup(request -> request
                .name("cg-vdc-" + stamp).enabled(false));
        String groupId = group.connectionGroup().id();
        String routingEndpoint = group.connectionGroup().routingEndpoint();
        cleanup.register(() -> client.deleteConnectionGroup(request -> request.id(groupId).ifMatch(group.eTag())));
        String zoneId = route53.createHostedZone(request -> request.name(zone).callerReference("vdc-" + stamp))
                .hostedZone().id();
        cleanup.register(() -> route53.deleteHostedZone(request -> request.id(zoneId)));
        String tenantId = client.createDistributionTenant(request -> request
                        .distributionId(distributionId).name("vdc-" + stamp).connectionGroupId(groupId)
                        .domains(DomainItem.builder().domain(shop).build(), DomainItem.builder().domain(api).build(),
                                DomainItem.builder().domain(unzoned).build()))
                .distributionTenant().id();
        cleanup.register(() -> disableAndDelete(client, tenantId));
        pointAt(route53, zoneId, ChangeAction.CREATE, shop, zone, routingEndpoint);
        cleanup.register(() -> pointAt(route53, zoneId, ChangeAction.DELETE, shop, zone, routingEndpoint));

        List<DnsConfiguration> all = client.verifyDnsConfiguration(request -> request.identifier(tenantId))
                .dnsConfigurationList();
        List<DnsConfiguration> one = client.verifyDnsConfiguration(request -> request.identifier(tenantId)
                .domain(api)).dnsConfigurationList();
        AwsServiceException notHeld = assertAwsError("InvalidArgument", 400,
                () -> client.verifyDnsConfiguration(request -> request.identifier(tenantId)
                        .domain("not a domain !! ..")));

        assertEquals(List.of(shop, api, unzoned), all.stream().map(DnsConfiguration::domain).toList());
        assertEquals(List.of(DnsConfigurationStatus.VALID_CONFIGURATION, DnsConfigurationStatus.INVALID_CONFIGURATION,
                DnsConfigurationStatus.UNKNOWN_CONFIGURATION), all.stream().map(DnsConfiguration::status).toList());
        assertNull(all.getFirst().reason());
        assertTrue(all.getLast().reason().contains("DNS"), all.getLast().reason());
        assertEquals(List.of(api), one.stream().map(DnsConfiguration::domain).toList());
        assertEquals("The specified domain name isn't associated with the distribution tenant. Specify another "
                + "domain name and try again.", notHeld.awsErrorDetails().errorMessage());
    }

    @Test
    void listDomainConflictsFindsTheWildcardThatCoversADomainAndHidesHalfOfEachId() {
        CloudFrontClient client = client();
        AcmClient acm = AwsTestClients.create(AcmClient.builder(), "000000000000", Region.US_EAST_1, endpoint);
        cleanup.register(client::close);
        cleanup.register(acm::close);
        String distributionId = createDistribution(client, "tenant-only");
        cleanup.register(() -> disableAndDeleteDistribution(client, distributionId));
        String stamp = stamp();
        String zone = "ldc-" + stamp + ".example.com";
        String shop = "shop." + zone;
        String wildcardTenant = client.createDistributionTenant(request -> request
                        .distributionId(distributionId).name("ldc-wild-" + stamp)
                        .domains(DomainItem.builder().domain("*." + zone).build()))
                .distributionTenant().id();
        cleanup.register(() -> disableAndDelete(client, wildcardTenant));
        String shopTenant = client.createDistributionTenant(request -> request
                        .distributionId(distributionId).name("ldc-shop-" + stamp)
                        .domains(DomainItem.builder().domain(shop).build())
                        .managedCertificateRequest(ManagedCertificateRequest.builder()
                                .validationTokenHost(ValidationTokenHost.SELF_HOSTED).build()))
                .distributionTenant().id();
        cleanup.register(() -> disableAndDeleteWithItsCertificate(client, acm, shopTenant));

        ListDomainConflictsResponse first = client.listDomainConflicts(request -> request.domain(shop)
                .domainControlValidationResource(resource -> resource.distributionTenantId(shopTenant)).maxItems(1));
        ListDomainConflictsResponse second = client.listDomainConflicts(request -> request.domain(shop)
                .domainControlValidationResource(resource -> resource.distributionTenantId(shopTenant))
                .marker(first.nextMarker()).maxItems(1));
        AwsServiceException uncertified = assertAwsError("InvalidArgument", 400,
                () -> client.listDomainConflicts(request -> request.domain(shop)
                        .domainControlValidationResource(resource -> resource.distributionTenantId(wildcardTenant))));

        DomainConflict wildcard = first.domainConflicts().getFirst();
        assertEquals(1, first.domainConflicts().size());
        assertEquals("*." + zone, wildcard.domain());
        assertEquals(DistributionResourceType.DISTRIBUTION_TENANT, wildcard.resourceType());
        assertEquals("*".repeat(15) + wildcardTenant.substring(15), wildcard.resourceId());
        assertEquals("******000000", wildcard.accountId());
        assertEquals(List.of(shop), second.domainConflicts().stream().map(DomainConflict::domain).toList());
        assertNull(second.nextMarker());
        assertEquals("There must be at least one certificate in the distribution tenant or distribution, or there "
                + "must be a managed certificate request", uncertified.awsErrorDetails().errorMessage());
    }

    /** Deletes a tenant and then the managed certificate it requested, which ACM refuses while the tenant exists. */
    private void disableAndDeleteWithItsCertificate(CloudFrontClient client, AcmClient acm, String tenantId) {
        String certificateArn = client.getManagedCertificateDetails(request -> request.identifier(tenantId))
                .managedCertificateDetails().certificateArn();
        disableAndDelete(client, tenantId);
        acm.deleteCertificate(request -> request.certificateArn(certificateArn));
    }

    /**
     * Points {@code subdomain} at {@code target} with a CNAME record, and the zone apex with a TXT record at
     * {@code _.<zone>}: two of the ways the CloudFront Developer Guide lists for a domain to point at CloudFront.
     */
    private static void pointAt(Route53Client route53, String zoneId, ChangeAction action, String subdomain,
                                String zone, String target) {
        route53.changeResourceRecordSets(request -> request.hostedZoneId(zoneId).changeBatch(batch -> batch.changes(
                Change.builder().action(action).resourceRecordSet(ResourceRecordSet.builder()
                        .name(subdomain).type(RRType.CNAME).ttl(60L)
                        .resourceRecords(ResourceRecord.builder().value(target).build()).build()).build(),
                Change.builder().action(action).resourceRecordSet(ResourceRecordSet.builder()
                        .name("_." + zone).type(RRType.TXT).ttl(60L)
                        .resourceRecords(ResourceRecord.builder().value("\"" + target + "\"").build()).build())
                        .build())));
    }

    private String createDistribution(CloudFrontClient client, String connectionMode) {
        return createDistribution(client, connectionMode, null).distribution().id();
    }

    private CreateDistributionResponse createDistribution(
            CloudFrontClient client, String connectionMode, TenantConfig tenantConfig) {
        DistributionConfig.Builder config = DistributionConfig.builder()
                .callerReference("tenant-config-" + stamp())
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
                .connectionMode(connectionMode);
        if (tenantConfig != null) {
            config.tenantConfig(tenantConfig);
        }
        return client.createDistribution(request -> request.distributionConfig(config.build()));
    }

    private void assertTenantParameterDefinitions(TenantConfig tenantConfig) {
        assertNotNull(tenantConfig);
        assertEquals(2, tenantConfig.parameterDefinitions().size());
        assertEquals("tenantDomain", tenantConfig.parameterDefinitions().get(0).name());
        assertTrue(tenantConfig.parameterDefinitions().get(0).definition()
                .stringSchema().required());
        assertEquals("tier", tenantConfig.parameterDefinitions().get(1).name());
        assertFalse(tenantConfig.parameterDefinitions().get(1).definition()
                .stringSchema().required());
        assertEquals(" standard ", tenantConfig.parameterDefinitions().get(1).definition()
                .stringSchema().defaultValue());
        assertEquals(" Tenant service tier ", tenantConfig.parameterDefinitions().get(1).definition()
                .stringSchema().comment());
    }

    private void disableAndDeleteDistribution(CloudFrontClient client, String distributionId) {
        try {
            String etag = client.getDistribution(request -> request.id(distributionId)).eTag();
            client.updateDistribution(request -> request.id(distributionId).ifMatch(etag)
                    .distributionConfig(client.getDistributionConfig(byId -> byId.id(distributionId))
                            .distributionConfig().toBuilder().enabled(false).build()));
            String freshEtag = client.getDistribution(request -> request.id(distributionId)).eTag();
            client.deleteDistribution(request -> request.id(distributionId).ifMatch(freshEtag));
        } catch (NoSuchDistributionException | InvalidIfMatchVersionException | PreconditionFailedException
                 | ResourceNotDisabledException | CannotDeleteEntityWhileInUseException ignored) {
            // teardown only: the emulator state is per-test, so a partially cleaned distribution cannot leak into another test
        }
    }

    private void disableAndDelete(CloudFrontClient client, String id) {
        try {
            String etag = client.getDistributionTenant(request -> request.identifier(id)).eTag();
            client.updateDistributionTenant(request -> request.id(id).ifMatch(etag).enabled(false));
            String freshEtag = client.getDistributionTenant(request -> request.identifier(id)).eTag();
            client.deleteDistributionTenant(request -> request.id(id).ifMatch(freshEtag));
        } catch (EntityNotFoundException | InvalidIfMatchVersionException | PreconditionFailedException
                 | ResourceNotDisabledException | EntityAlreadyExistsException ignored) {
            // teardown only: the emulator state is per-test, so a partially cleaned tenant cannot leak into another test
        }
    }

    @Test
    void aWebAclAssociatesWithATenantAndDisassociatesFromIt() {
        try (CloudFrontClient client = client()) {
            String distributionId = createDistribution(client, "tenant-only");
            String stamp = stamp();
            String aclArn = webAcl("assoc-" + stamp, "CLOUDFRONT");
            String regionalArn = webAcl("regional-" + stamp, "REGIONAL");
            CreateDistributionTenantResponse created = client.createDistributionTenant(request -> request
                    .distributionId(distributionId).name("waf-" + stamp)
                    .domains(DomainItem.builder().domain("waf-" + stamp + ".example.com").build()));
            String id = created.distributionTenant().id();
            try {
                AssociateDistributionTenantWebAclResponse associated = client.associateDistributionTenantWebACL(
                        request -> request.id(id).webACLArn(aclArn).ifMatch(created.eTag()));
                assertEquals(id, associated.id());
                assertEquals(aclArn, associated.webACLArn());
                GetDistributionTenantResponse read = client.getDistributionTenant(request -> request.identifier(id));
                assertEquals(associated.eTag(), read.eTag());
                assertEquals("override", read.distributionTenant().customizations().webAcl().actionAsString());
                assertEquals(aclArn, read.distributionTenant().customizations().webAcl().arn());

                AwsServiceException regional = assertAwsError("InvalidArgument", 400,
                        () -> client.associateDistributionTenantWebACL(
                                request -> request.id(id).webACLArn(regionalArn).ifMatch(read.eTag())));
                assertEquals("The specified web ACL isn't valid. Specify a web ACL that was previously validated "
                        + "and try again.", regional.awsErrorDetails().errorMessage());
                assertAwsError("PreconditionFailed", 412, () -> client.associateDistributionTenantWebACL(
                        request -> request.id(id).webACLArn(aclArn).ifMatch(created.eTag())));
                AwsServiceException malformed = assertAwsError("InvalidArgument", 400,
                        () -> client.disassociateDistributionTenantWebACL(
                                request -> request.id("NOSUCHTENANT").ifMatch(read.eTag())));
                assertEquals("Id format is invalid", malformed.awsErrorDetails().errorMessage());

                DisassociateDistributionTenantWebAclResponse cleared = client.disassociateDistributionTenantWebACL(
                        request -> request.id(id).ifMatch(read.eTag()));
                assertEquals(id, cleared.id());
                GetDistributionTenantResponse after = client.getDistributionTenant(request -> request.identifier(id));
                assertEquals(cleared.eTag(), after.eTag());
                assertNull(after.distributionTenant().customizations());
                assertEquals(after.eTag(), client.disassociateDistributionTenantWebACL(
                        request -> request.id(id).ifMatch(after.eTag())).eTag());
            } finally {
                disableAndDelete(client, id);
                disableAndDeleteDistribution(client, distributionId);
            }
        }
    }

    @Test
    void aTenantsInvalidationsAreCreatedReadAndListedMostRecentFirst() {
        try (CloudFrontClient client = client()) {
            String distributionId = createDistribution(client, "tenant-only");
            String stamp = stamp();
            CreateDistributionTenantResponse created = client.createDistributionTenant(request -> request
                    .distributionId(distributionId).name("inv-" + stamp)
                    .domains(DomainItem.builder().domain("inv-" + stamp + ".example.com").build()));
            String id = created.distributionTenant().id();
            try {
                CreateInvalidationForDistributionTenantResponse first = client.createInvalidationForDistributionTenant(
                        request -> request.id(id).invalidationBatch(batch -> batch.callerReference("a-" + stamp)
                                .paths(paths -> paths.quantity(1).items("/one/*"))));
                CreateInvalidationForDistributionTenantResponse second = client.createInvalidationForDistributionTenant(
                        request -> request.id(id).invalidationBatch(batch -> batch.callerReference("b-" + stamp)
                                .paths(paths -> paths.quantity(2).items("/two", "/three"))));
                assertEquals(201, first.sdkHttpResponse().statusCode());
                assertTrue(first.location().endsWith(
                        "/2020-05-31/distribution-tenant/" + id + "/invalidation/" + first.invalidation().id()));
                assertEquals("Completed", first.invalidation().status());

                assertEquals(List.of("/two", "/three"), client.getInvalidationForDistributionTenant(request -> request
                                .distributionTenantId(id).id(second.invalidation().id()))
                        .invalidation().invalidationBatch().paths().items());
                assertEquals(List.of(second.invalidation().id(), first.invalidation().id()),
                        client.listInvalidationsForDistributionTenant(request -> request.id(id))
                                .invalidationList().items().stream().map(InvalidationSummary::id).toList());

                AwsServiceException unknown = assertAwsError("EntityNotFound", 404,
                        () -> client.getInvalidationForDistributionTenant(
                                request -> request.distributionTenantId(id).id("IDOESNOTEXIST")));
                assertEquals("The specified invalidation does not exist.", unknown.awsErrorDetails().errorMessage());
                AwsServiceException malformed = assertAwsError("EntityNotFound", 404,
                        () -> client.getInvalidationForDistributionTenant(
                                request -> request.distributionTenantId("NOSUCHTENANT").id("IDOESNOTEXIST")));
                assertEquals("DistributionTenantId format is invalid", malformed.awsErrorDetails().errorMessage());
            } finally {
                disableAndDelete(client, id);
                disableAndDeleteDistribution(client, distributionId);
            }
        }
    }

    @Test
    void bothInvalidationRoutesCheckTheBatchAndAnswerAReplayWithTheOriginal() {
        try (CloudFrontClient client = client()) {
            String distributionId = createDistribution(client, "tenant-only");
            String stamp = stamp();
            String id = client.createDistributionTenant(request -> request.distributionId(distributionId)
                            .name("batch-" + stamp)
                            .domains(DomainItem.builder().domain("batch-" + stamp + ".example.com").build()))
                    .distributionTenant().id();
            String one = "<Paths><Quantity>1</Quantity><Items><Path>/*</Path></Items></Paths>";
            try {
                for (String route : new String[] {"distribution/" + distributionId, "distribution-tenant/" + id}) {
                    String url = endpoint + "2020-05-31/" + route + "/invalidation";
                    refusedBatch(url, "", "MalformedXML", missingMember("invalidationBatch"));
                    refusedBatch(url, batchXml(one), "MalformedXML",
                            missingMember("invalidationBatch.callerReference"));
                    refusedBatch(url, batchXml("<CallerReference>r</CallerReference>"), "MalformedXML",
                            missingMember("invalidationBatch.paths"));
                    refusedBatch(url, batchXml("<Paths><Items><Path>/*</Path></Items></Paths>"
                            + "<CallerReference>r</CallerReference>"), "MalformedXML",
                            missingMember("invalidationBatch.paths.quantity"));
                    refusedBatch(url, batchXml("<Paths><Quantity>2</Quantity><Items><Path>/*</Path></Items>"
                            + "</Paths><CallerReference>r</CallerReference>"), "InconsistentQuantities",
                            "The specified quantity of Paths (2) does not match the actual quantity supplied (1).");

                    String batch = batchXml(one + "<CallerReference>r-" + stamp + "</CallerReference>");
                    String original = postBatch(url, batch).then().statusCode(201).extract().path("Invalidation.Id");
                    postBatch(url, batch).then().statusCode(201).body("Invalidation.Id", equalTo(original));
                    refusedBatch(url, batchXml("<Paths><Quantity>1</Quantity><Items><Path>/index.html</Path>"
                            + "</Items></Paths><CallerReference>r-" + stamp + "</CallerReference>"),
                            "InvalidArgument", "Your request contains a caller reference that was used for a "
                                    + "previous invalidation batch for the same distribution.");
                    given().when().get(url).then().statusCode(200)
                            .body("InvalidationList.Quantity", equalTo("1"))
                            .body("InvalidationList.Items.InvalidationSummary.Id", equalTo(original));
                }
                refusedBatch(endpoint + "2020-05-31/distribution-tenant/NOSUCHTENANT/invalidation",
                        batchXml("<Paths><Quantity>2</Quantity><Items><Path>/*</Path></Items></Paths>"
                                + "<CallerReference>r</CallerReference>"), "InvalidArgument", "Id format is invalid");
            } finally {
                disableAndDelete(client, id);
                disableAndDeleteDistribution(client, distributionId);
            }
        }
    }

    @Test
    void anInvalidationReadsItsDistributionAfterTheRequiredMembersAndBeforeTheQuantity() {
        String url = endpoint + "2020-05-31/distribution/EMISSING000000/invalidation";
        String mismatch = "<Paths><Quantity>2</Quantity><Items><Path>/*</Path></Items></Paths>";

        refusedBatch(url, batchXml(mismatch), "MalformedXML", missingMember("invalidationBatch.callerReference"));
        postBatch(url, batchXml(mismatch + "<CallerReference>r</CallerReference>")).then().statusCode(404)
                .body("ErrorResponse.Error.Code", equalTo("NoSuchDistribution"))
                .body("ErrorResponse.Error.Message", equalTo("The specified distribution does not exist."));
    }

    private static Response postBatch(String url, String body) {
        return given().contentType("application/xml").body(body).when().post(url);
    }

    private static void refusedBatch(String url, String body, String code, String message) {
        postBatch(url, body).then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo(code))
                .body("ErrorResponse.Error.Message", equalTo(message));
    }

    private static String batchXml(String members) {
        return "<InvalidationBatch xmlns=\"" + CLOUDFRONT_NS + "\">" + members + "</InvalidationBatch>";
    }

    private static String missingMember(String member) {
        return "1 validation error detected: Value null at '" + member
                + "' failed to satisfy constraint: Member must not be null";
    }

    /**
     * A web ACL of {@code scope} allowing every request, made through the WAFv2 API in us-east-1 and deleted after
     * the test; its ARN.
     */
    private String webAcl(String name, String scope) {
        JsonPath created = RestAssuredJsonUtils.awsAction("AWSWAF_20190729", "CreateWebACL",
                        "{\"Name\":\"" + name + "\",\"Scope\":\"" + scope + "\",\"DefaultAction\":{\"Allow\":{}},"
                                + "\"VisibilityConfig\":{\"SampledRequestsEnabled\":false,"
                                + "\"CloudWatchMetricsEnabled\":false,\"MetricName\":\"" + name + "\"}}")
                .then().statusCode(200).extract().jsonPath();
        webAcls.add(new CreatedWebAcl(name, scope, created.getString("Summary.Id"),
                created.getString("Summary.LockToken")));
        return created.getString("Summary.ARN");
    }

    private record CreatedWebAcl(String name, String scope, String id, String lockToken) {
    }

    private static String stamp() {
        return Long.toString(System.nanoTime(), 36);
    }

    private CloudFrontClient client() {
        return AwsTestClients.create(CloudFrontClient.builder(), "000000000000", Region.US_EAST_1, endpoint);
    }
}
