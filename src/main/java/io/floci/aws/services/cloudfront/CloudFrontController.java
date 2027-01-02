package io.floci.aws.services.cloudfront;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.XmlBodies;
import io.floci.aws.core.common.XmlTags;
import io.floci.aws.services.cloudfront.model.CacheBehavior;
import io.floci.aws.services.cloudfront.model.CacheBehaviorSettings;
import io.floci.aws.services.cloudfront.model.CachePolicy;
import io.floci.aws.services.cloudfront.model.CloudFrontFunction;
import io.floci.aws.services.cloudfront.model.CloudFrontOriginAccessIdentity;
import io.floci.aws.services.cloudfront.model.ConnectionGroup;
import io.floci.aws.services.cloudfront.model.ContinuousDeploymentPolicy;
import io.floci.aws.services.cloudfront.model.DefaultCacheBehavior;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.DistributionConfig;
import io.floci.aws.services.cloudfront.model.DistributionTenant;
import io.floci.aws.services.cloudfront.model.DnsConfiguration;
import io.floci.aws.services.cloudfront.model.DomainConflict;
import io.floci.aws.services.cloudfront.model.FieldLevelEncryptionConfig;
import io.floci.aws.services.cloudfront.model.FieldLevelEncryptionProfile;
import io.floci.aws.services.cloudfront.model.Invalidation;
import io.floci.aws.services.cloudfront.model.KeyGroup;
import io.floci.aws.services.cloudfront.model.KeyValueStore;
import io.floci.aws.services.cloudfront.model.ManagedCertificateDetails;
import io.floci.aws.services.cloudfront.model.ManagedCertificateRequest;
import io.floci.aws.services.cloudfront.model.MonitoringSubscription;
import io.floci.aws.services.cloudfront.model.Origin;
import io.floci.aws.services.cloudfront.model.OriginAccessControl;
import io.floci.aws.services.cloudfront.model.OriginRequestPolicy;
import io.floci.aws.services.cloudfront.model.PublicKey;
import io.floci.aws.services.cloudfront.model.RealtimeLogConfig;
import io.floci.aws.services.cloudfront.model.ResponseHeadersPolicy;
import io.floci.aws.services.cloudfront.model.StreamingDistribution;
import io.floci.aws.services.cloudfront.model.TenantCustomizations;
import io.floci.core.xml.XmlBuilder;
import io.floci.core.xml.XmlParser;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;

import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

import static io.floci.aws.core.common.Strings.blankToNull;

@Path("/2020-05-31")
public class CloudFrontController {

    private static final Logger LOG = Logger.getLogger(CloudFrontController.class);

    private static final String NS = AwsNamespaces.CLOUDFRONT;
    private static final String XML = "application/xml";
    private static final String OCTET_STREAM = "application/octet-stream";
    private static final String GEO_RESTRICTION = "GeoRestriction";
    private static final String ORIGIN_GROUPS = "OriginGroups";
    private static final String ITEMS = "Items";
    private static final String LOCATION = "Location";
    private static final String LOCATIONS = "Locations";
    private static final String QUANTITY = "Quantity";
    private static final String RESTRICTION_TYPE = "RestrictionType";
    private static final String RESTRICTIONS = "Restrictions";
    private static final String DEFAULT_GEO_RESTRICTION_TYPE = "none";
    private static final int EMPTY_QUANTITY = 0;
    private static final int MAX_TENANT_CONFIG_DEPTH = 32;
    private static final int MAX_TENANT_PARAMETER_DEFINITIONS = 5;

    /**
     * Origin timeout constraints from the CloudFront {@code CustomOriginConfig} and
     * {@code Origin} API references. The range checks for the origin timeout settings live in
     * {@link CloudFrontService#createDistribution} so the CloudFormation path shares one copy;
     * the parser only rejects non-numeric values. {@code ResponseCompletionTimeout} has no
     * enforced maximum when unset (represented here as 0), but when set must be at least
     * {@code OriginReadTimeout}. The timeout bounds live in {@link CloudFrontOriginTimeouts},
     * shared with the serving layer that applies them.
     */
    private static final int DEFAULT_RESPONSE_COMPLETION_TIMEOUT_SECONDS = 0;

    private final CloudFrontService service;

    @Inject
    public CloudFrontController(CloudFrontService service) {
        this.service = service;
    }

    // ── Distributions ─────────────────────────────────────────────────────────

    @POST
    @Path("/distribution")
    public Response createDistribution(@Context UriInfo uriInfo, String body) {
        try {
            boolean withTags = uriInfo.getQueryParameters().containsKey("WithTags");
            validateRequestXml(body, withTags ? "DistributionConfigWithTags" : "DistributionConfig");
            DistributionConfig config = parseDistributionConfig(body);
            Map<String, String> tags = withTags ? parseTags(body) : Map.of();
            Distribution dist = new Distribution();
            dist.setConfig(config);
            dist = service.createDistribution(dist, tags);
            String xml = xmlDistribution(dist);
            return Response.created(URI.create("/2020-05-31/distribution/" + dist.getId()))
                    .type(XML)
                    .header("ETag", dist.getEtag())
                    .entity(xml)
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/distribution/{Id}")
    public Response getDistribution(@PathParam("Id") String id) {
        try {
            Distribution dist = service.getDistribution(id);
            String xml = xmlDistribution(dist);
            return Response.ok(xml, XML).header("ETag", dist.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/distribution/{Id}/config")
    public Response getDistributionConfig(@PathParam("Id") String id) {
        try {
            Distribution dist = service.getDistribution(id);
            String xml = new XmlBuilder()
                    .start("DistributionConfig", NS)
                    .raw(xmlDistributionConfigBody(dist.getConfig()))
                    .end("DistributionConfig")
                    .build();
            return Response.ok(xml, XML).header("ETag", dist.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @PUT
    @Path("/distribution/{Id}/config")
    public Response updateDistribution(@PathParam("Id") String id,
                                       @HeaderParam("If-Match") String ifMatch,
                                       String body) {
        try {
            requireWellFormed(body);
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            DistributionConfig config = parseDistributionConfig(body);
            Distribution updated = new Distribution();
            updated.setConfig(config);
            updated = service.updateDistribution(id, ifMatch, updated);
            String xml = xmlDistribution(updated);
            return Response.ok(xml, XML).header("ETag", updated.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @DELETE
    @Path("/distribution/{Id}")
    public Response deleteDistribution(@PathParam("Id") String id,
                                       @HeaderParam("If-Match") String ifMatch) {
        try {
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            service.deleteDistribution(id, ifMatch);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/distribution")
    public Response listDistributions(@QueryParam("Marker") String marker,
                                      @QueryParam("MaxItems") @DefaultValue("100") int maxItems) {
        try {
            Page<Distribution> page = page(
                    service.listDistributions(marker, paginationFetchLimit(maxItems)),
                    maxItems, Distribution::getId);
            int totalDistributions =
                    service.listDistributions(null, Integer.MAX_VALUE).size();
            return distributionListResponse(page, totalDistributions, marker, maxItems);
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @PUT
    @Path("/distribution/{TargetDistributionId}/associate-alias")
    public Response associateAlias(@PathParam("TargetDistributionId") String targetId,
                                   @QueryParam("Alias") String alias) {
        try {
            service.associateAlias(targetId, alias);
            return Response.ok("", XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── Connection groups ─────────────────────────────────────────────────────

    @POST
    @Path("/connection-group")
    public Response createConnectionGroup(String body) {
        try {
            requireWellFormed(body);
            Map<String, String> request = XmlParser.extractGroups(body, "CreateConnectionGroupRequest")
                    .stream().findFirst().orElse(Map.of());
            ConnectionGroup group = service.createConnectionGroup(
                    request.get("Name"),
                    blankToNull(request.get("AnycastIpListId")),
                    xmlBoolean(request.get("Enabled")),
                    xmlBoolean(request.get("Ipv6Enabled")),
                    viewerFallbackDistributionId(body),
                    parseTags(body));
            return Response.created(URI.create("/2020-05-31/connection-group/" + group.getId()))
                    .type(XML)
                    .header("ETag", group.getEtag())
                    .entity(xmlConnectionGroup(group, "ConnectionGroup"))
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/connection-group/{Identifier}")
    public Response getConnectionGroup(@PathParam("Identifier") String identifier) {
        try {
            ConnectionGroup group = service.getConnectionGroup(identifier);
            return Response.ok(xmlConnectionGroup(group, "ConnectionGroup"), XML)
                    .header("ETag", group.getEtag())
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/connection-group")
    public Response getConnectionGroupByRoutingEndpoint(@QueryParam("RoutingEndpoint") String endpoint) {
        try {
            ConnectionGroup group = service.getConnectionGroupByRoutingEndpoint(endpoint);
            return Response.ok(xmlConnectionGroup(group, "ConnectionGroup"), XML)
                    .header("ETag", group.getEtag())
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @PUT
    @Path("/connection-group/{Id}")
    public Response updateConnectionGroup(@PathParam("Id") String id,
                                          @HeaderParam("If-Match") String ifMatch,
                                          String body) {
        try {
            requireWellFormed(body);
            Map<String, String> request = XmlParser.extractGroups(body, "UpdateConnectionGroupRequest")
                    .stream().findFirst().orElse(Map.of());
            ConnectionGroup group = service.updateConnectionGroup(id, ifMatch,
                    blankToNull(request.get("AnycastIpListId")),
                    xmlBoolean(request.get("Enabled")),
                    xmlBoolean(request.get("Ipv6Enabled")),
                    viewerFallbackDistributionId(body));
            return Response.ok(xmlConnectionGroup(group, "ConnectionGroup"), XML)
                    .header("ETag", group.getEtag())
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @DELETE
    @Path("/connection-group/{Id}")
    public Response deleteConnectionGroup(@PathParam("Id") String id,
                                          @HeaderParam("If-Match") String ifMatch) {
        try {
            service.deleteConnectionGroup(id, ifMatch);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @POST
    @Path("/connection-groups")
    public Response listConnectionGroups(String body) {
        try {
            requireWellFormed(body);
            Map<String, String> request = XmlParser.extractGroups(body, "ListConnectionGroupsRequest")
                    .stream().findFirst().orElse(Map.of());
            String marker = request.get("Marker");
            Integer maxItems = parseMaxItems(request.get("MaxItems"));
            String anycastIpListId = null;
            for (Map<String, String> filter : XmlParser.extractGroups(body, "ConnectionGroupAssociationFilter")) {
                anycastIpListId = blankToNull(filter.get("AnycastIpListId"));
            }
            int pageSize = maxItems == null ? 100 : maxItems;
            Page<ConnectionGroup> page = page(
                    service.listConnectionGroups(marker, paginationFetchLimit(pageSize), anycastIpListId),
                    pageSize, ConnectionGroup::getName);
            XmlBuilder xml = new XmlBuilder()
                    .start("ListConnectionGroupsResult", NS)
                    .start("ConnectionGroups");
            for (ConnectionGroup group : page.items()) {
                xml.raw(xmlConnectionGroup(group, "ConnectionGroupSummary"));
            }
            xml.end("ConnectionGroups")
                    .elem("NextMarker", page.nextMarker())
                    .end("ListConnectionGroupsResult");
            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/distributionsByConnectionMode/{ConnectionMode}")
    public Response listDistributionsByConnectionMode(@PathParam("ConnectionMode") String connectionMode,
                                                      @QueryParam("Marker") String marker,
                                                      @QueryParam("MaxItems") @DefaultValue("100") int maxItems) {
        try {
            Page<Distribution> page = page(
                    service.listDistributionsByConnectionMode(connectionMode, marker,
                            paginationFetchLimit(maxItems)),
                    maxItems, Distribution::getId);
            int totalDistributions = service
                    .listDistributionsByConnectionMode(connectionMode, null, Integer.MAX_VALUE).size();
            return distributionListResponse(page, totalDistributions, marker, maxItems);
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response distributionListResponse(Page<Distribution> page, int totalDistributions,
                                              String marker, int maxItems) {
        XmlBuilder xml = new XmlBuilder()
                .start("DistributionList", NS)
                .elem("Marker", marker != null ? marker : "")
                .elem("NextMarker", page.nextMarker())
                .elem("MaxItems", maxItems)
                .elem("IsTruncated", page.truncated())
                .elem("Quantity", totalDistributions)
                .start("Items");
        for (Distribution d : page.items()) {
            xml.raw(xmlDistributionSummary(d));
        }
        xml.end("Items").end("DistributionList");
        return Response.ok(xml.build(), XML).build();
    }

    // ── Distribution tenants ──────────────────────────────────────────────────

    @POST
    @Path("/distribution-tenant")
    public Response createDistributionTenant(String body) {
        try {
            requireWellFormed(body);
            XmlParser.XmlElement request = XmlParser.extractElementTree(body, "CreateDistributionTenantRequest");
            DistributionTenant tenant = service.createDistributionTenant(
                    tenantText(request, "DistributionId"),
                    tenantText(request, "Name"),
                    tenantDomains(request),
                    parseTags(body),
                    tenantCustomizations(request),
                    tenantParameters(request),
                    tenantText(request, "ConnectionGroupId"),
                    xmlBoolean(tenantText(request, "Enabled")),
                    managedCertificateRequest(request));
            return Response.created(URI.create("/2020-05-31/distribution-tenant/" + tenant.getId()))
                    .type(XML)
                    .header("ETag", tenant.getEtag())
                    .entity(xmlDistributionTenant(tenant))
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/distribution-tenant/{Identifier}")
    public Response getDistributionTenant(@PathParam("Identifier") String identifier) {
        try {
            DistributionTenant tenant = service.readDistributionTenant(identifier);
            return Response.ok(xmlDistributionTenant(tenant), XML)
                    .header("ETag", tenant.getEtag())
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/distribution-tenant")
    public Response getDistributionTenantByDomain(@QueryParam("domain") String domain) {
        try {
            DistributionTenant tenant = service.getDistributionTenantByDomain(domain);
            return Response.ok(xmlDistributionTenant(tenant), XML)
                    .header("ETag", tenant.getEtag())
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/managed-certificate/{Identifier}")
    public Response getManagedCertificateDetails(@PathParam("Identifier") String identifier) {
        try {
            ManagedCertificateDetails details = service.getManagedCertificateDetails(identifier);
            XmlBuilder xml = new XmlBuilder().start("ManagedCertificateDetails", NS)
                    .elem("CertificateArn", details.certificateArn())
                    .elem("CertificateStatus", details.certificateStatus());
            if (!details.validationTokenDetails().isEmpty()) {
                // The list declares no member name either, so the SDKs read its items as member elements.
                xml.start("ValidationTokenDetails");
                for (ManagedCertificateDetails.ValidationTokenDetail token : details.validationTokenDetails()) {
                    xml.start("member")
                            .elem("Domain", token.domain())
                            .elem("RedirectFrom", token.redirectFrom())
                            .elem("RedirectTo", token.redirectTo())
                            .end("member");
                }
                xml.end("ValidationTokenDetails");
            }
            xml.elem("ValidationTokenHost", details.validationTokenHost());
            return Response.ok(xml.end("ManagedCertificateDetails").build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @POST
    @Path("/verify-dns-configuration")
    public Response verifyDnsConfiguration(String body) {
        try {
            requireWellFormed(body);
            XmlParser.XmlElement request = XmlParser.extractElementTree(body, "VerifyDnsConfigurationRequest");
            List<DnsConfiguration> configurations = service.verifyDnsConfiguration(
                    tenantText(request, "Identifier"), tenantText(request, "Domain"));
            XmlBuilder xml = new XmlBuilder().start("VerifyDnsConfigurationResult", NS).start("DnsConfigurationList");
            for (DnsConfiguration configuration : configurations) {
                xml.start("DnsConfiguration")
                        .elem("Domain", configuration.domain())
                        .elem("Reason", configuration.reason())
                        .elem("Status", configuration.status())
                        .end("DnsConfiguration");
            }
            xml.end("DnsConfigurationList");
            return Response.ok(xml.end("VerifyDnsConfigurationResult").build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @POST
    @Path("/domain-conflicts")
    public Response listDomainConflicts(String body) {
        try {
            requireWellFormed(body);
            XmlParser.XmlElement request = XmlParser.extractElementTree(body, "ListDomainConflictsRequest");
            XmlParser.XmlElement resource = request == null ? null : request.child("DomainControlValidationResource");
            int pageSize = pageSizeOf(parseMaxItems(tenantText(request, "MaxItems")));
            Page<DomainConflict> page = page(service.listDomainConflicts(tenantText(request, "Domain"),
                            tenantText(resource, "DistributionId"), tenantText(resource, "DistributionTenantId"),
                            tenantText(request, "Marker"), paginationFetchLimit(pageSize)),
                    pageSize, DomainConflict::marker);
            XmlBuilder xml = new XmlBuilder().start("ListDomainConflictsResult", NS).start("DomainConflicts");
            for (DomainConflict conflict : page.items()) {
                xml.start("DomainConflicts")
                        .elem("AccountId", conflict.accountId())
                        .elem("Domain", conflict.domain())
                        .elem("ResourceId", conflict.resourceId())
                        .elem("ResourceType", conflict.resourceType())
                        .end("DomainConflicts");
            }
            xml.end("DomainConflicts").elem("NextMarker", page.nextMarker());
            return Response.ok(xml.end("ListDomainConflictsResult").build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @PUT
    @Path("/distribution-tenant/{Id}")
    public Response updateDistributionTenant(@PathParam("Id") String id,
                                             @HeaderParam("If-Match") String ifMatch,
                                             String body) {
        try {
            requireWellFormed(body);
            XmlParser.XmlElement request = XmlParser.extractElementTree(body, "UpdateDistributionTenantRequest");
            DistributionTenant tenant = service.updateDistributionTenant(id, ifMatch,
                    tenantText(request, "DistributionId"),
                    tenantDomains(request),
                    tenantCustomizations(request),
                    tenantParameters(request),
                    tenantText(request, "ConnectionGroupId"),
                    xmlBoolean(tenantText(request, "Enabled")),
                    managedCertificateRequest(request));
            return Response.ok(xmlDistributionTenant(tenant), XML)
                    .header("ETag", tenant.getEtag())
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @DELETE
    @Path("/distribution-tenant/{Id}")
    public Response deleteDistributionTenant(@PathParam("Id") String id,
                                             @HeaderParam("If-Match") String ifMatch) {
        try {
            service.deleteDistributionTenant(id, ifMatch);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @POST
    @Path("/distribution-tenants")
    public Response listDistributionTenants(String body) {
        try {
            requireWellFormed(body);
            Map<String, String> request = XmlParser.extractGroups(body, "ListDistributionTenantsRequest")
                    .stream().findFirst().orElse(Map.of());
            String distributionId = null;
            String connectionGroupId = null;
            for (Map<String, String> filter : XmlParser.extractGroups(body, "AssociationFilter")) {
                distributionId = blankToNull(filter.get("DistributionId"));
                connectionGroupId = blankToNull(filter.get("ConnectionGroupId"));
            }
            int pageSize = pageSizeOf(parseMaxItems(request.get("MaxItems")));
            Page<DistributionTenant> page = page(
                    service.listDistributionTenants(request.get("Marker"), paginationFetchLimit(pageSize),
                            distributionId, connectionGroupId),
                    pageSize, DistributionTenant::getName);
            return distributionTenantListResponse("ListDistributionTenantsResult", page);
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @POST
    @Path("/distribution-tenants-by-customization")
    public Response listDistributionTenantsByCustomization(String body) {
        try {
            requireWellFormed(body);
            Map<String, String> request =
                    XmlParser.extractGroups(body, "ListDistributionTenantsByCustomizationRequest")
                            .stream().findFirst().orElse(Map.of());
            int pageSize = pageSizeOf(parseMaxItems(request.get("MaxItems")));
            Page<DistributionTenant> page = page(
                    service.listDistributionTenantsByCustomization(request.get("Marker"),
                            paginationFetchLimit(pageSize), blankToNull(request.get("WebACLArn")),
                            blankToNull(request.get("CertificateArn"))),
                    pageSize, DistributionTenant::getName);
            return distributionTenantListResponse("ListDistributionTenantsByCustomizationResult", page);
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @PUT
    @Path("/distribution-tenant/{Id}/associate-web-acl")
    public Response associateDistributionTenantWebAcl(@PathParam("Id") String id,
                                                      @HeaderParam("If-Match") String ifMatch,
                                                      String body) {
        try {
            requireWellFormed(body);
            XmlParser.XmlElement request =
                    XmlParser.extractElementTree(body, "AssociateDistributionTenantWebACLRequest");
            String webAclArn = tenantText(request, "WebACLArn");
            DistributionTenant tenant = service.associateDistributionTenantWebAcl(id, webAclArn, ifMatch);
            String xml = new XmlBuilder()
                    .start("AssociateDistributionTenantWebACLResult", NS)
                    .elem("Id", tenant.getId())
                    .elem("WebACLArn", webAclArn)
                    .end("AssociateDistributionTenantWebACLResult")
                    .build();
            return Response.ok(xml, XML).header("ETag", tenant.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @PUT
    @Path("/distribution-tenant/{Id}/disassociate-web-acl")
    public Response disassociateDistributionTenantWebAcl(@PathParam("Id") String id,
                                                         @HeaderParam("If-Match") String ifMatch) {
        try {
            DistributionTenant tenant = service.disassociateDistributionTenantWebAcl(id, ifMatch);
            String xml = new XmlBuilder()
                    .start("DisassociateDistributionTenantWebACLResult", NS)
                    .elem("Id", tenant.getId())
                    .end("DisassociateDistributionTenantWebACLResult")
                    .build();
            return Response.ok(xml, XML).header("ETag", tenant.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @POST
    @Path("/distribution-tenant/{Id}/invalidation")
    public Response createInvalidationForDistributionTenant(@PathParam("Id") String id, String body) {
        try {
            Invalidation inv = service.createInvalidationForDistributionTenant(id,
                    () -> readInvalidation(body).get());
            return Response.created(
                            URI.create("/2020-05-31/distribution-tenant/" + id + "/invalidation/" + inv.getId()))
                    .type(XML)
                    .entity(xmlInvalidation(inv))
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/distribution-tenant/{DistributionTenantId}/invalidation/{Id}")
    public Response getInvalidationForDistributionTenant(@PathParam("DistributionTenantId") String tenantId,
                                                         @PathParam("Id") String invId) {
        try {
            return Response.ok(xmlInvalidation(service.getInvalidationForDistributionTenant(tenantId, invId)), XML)
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/distribution-tenant/{Id}/invalidation")
    public Response listInvalidationsForDistributionTenant(@PathParam("Id") String id,
                                                           @QueryParam("Marker") String marker,
                                                           @QueryParam("MaxItems") @DefaultValue("100") int maxItems) {
        try {
            Page<Invalidation> page = page(
                    service.listInvalidationsForDistributionTenant(id, marker, paginationFetchLimit(maxItems)),
                    maxItems, Invalidation::getId);
            return invalidationListResponse(page, marker, maxItems);
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private static int pageSizeOf(Integer maxItems) {
        return maxItems == null ? 100 : maxItems;
    }

    private Response distributionTenantListResponse(String root, Page<DistributionTenant> page) {
        XmlBuilder xml = new XmlBuilder()
                .start(root, NS)
                .elem("NextMarker", page.nextMarker())
                .start("DistributionTenantList");
        for (DistributionTenant tenant : page.items()) {
            xml.raw(xmlDistributionTenantSummary(tenant));
        }
        return Response.ok(xml.end("DistributionTenantList").end(root).build(), XML).build();
    }

    // ── Invalidations ─────────────────────────────────────────────────────────

    @POST
    @Path("/distribution/{Id}/invalidation")
    public Response createInvalidation(@PathParam("Id") String id, String body) {
        try {
            Invalidation inv = service.createInvalidation(id, readInvalidation(body));
            return Response.created(
                            URI.create("/2020-05-31/distribution/" + id + "/invalidation/" + inv.getId()))
                    .type(XML)
                    .entity(xmlInvalidation(inv))
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/distribution/{Id}/invalidation/{InvId}")
    public Response getInvalidation(@PathParam("Id") String id,
                                    @PathParam("InvId") String invId) {
        try {
            return Response.ok(xmlInvalidation(service.getInvalidation(id, invId)), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/distribution/{Id}/invalidation")
    public Response listInvalidations(@PathParam("Id") String id,
                                      @QueryParam("Marker") String marker,
                                      @QueryParam("MaxItems") @DefaultValue("100") int maxItems) {
        try {
            Page<Invalidation> page = page(
                    service.listInvalidations(id, marker, paginationFetchLimit(maxItems)),
                    maxItems, Invalidation::getId);
            return invalidationListResponse(page, marker, maxItems);
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private static Response invalidationListResponse(Page<Invalidation> page, String marker, int maxItems) {
        XmlBuilder xml = new XmlBuilder()
                .start("InvalidationList", NS)
                .elem("Marker", marker != null ? marker : "")
                .elem("NextMarker", page.nextMarker())
                .elem("MaxItems", maxItems)
                .elem("IsTruncated", page.truncated())
                .elem("Quantity", page.items().size())
                .start("Items");
        for (Invalidation inv : page.items()) {
            xml.start("InvalidationSummary")
                    .elem("Id", inv.getId())
                    .elem("Status", inv.getStatus())
                    .elem("CreateTime", inv.getCreateTime() != null ? inv.getCreateTime().toString() : "")
                    .end("InvalidationSummary");
        }
        xml.end("Items").end("InvalidationList");
        return Response.ok(xml.build(), XML).build();
    }

    // ── Cache Policies ────────────────────────────────────────────────────────

    @POST
    @Path("/cache-policy")
    public Response createCachePolicy(String body) {
        try {
            requireWellFormed(body);
            CachePolicy policy = parseCachePolicy(body);
            policy = service.createCachePolicy(policy);
            String xml = xmlCachePolicyResponse(policy);
            return Response.created(URI.create("/2020-05-31/cache-policy/" + policy.getId()))
                    .type(XML)
                    .header("ETag", policy.getEtag())
                    .entity(xml)
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/cache-policy/{Id}")
    public Response getCachePolicy(@PathParam("Id") String id) {
        try {
            CachePolicy policy = service.getCachePolicy(id);
            return Response.ok(xmlCachePolicyResponse(policy), XML)
                    .header("ETag", policy.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/cache-policy/{Id}/config")
    public Response getCachePolicyConfig(@PathParam("Id") String id) {
        try {
            CachePolicy policy = service.getCachePolicy(id);
            XmlBuilder xml = new XmlBuilder()
                    .start("CachePolicyConfig", NS)
                    .elem("Name", policy.getName())
                    .elem("Comment", policy.getComment() != null ? policy.getComment() : "");
            CloudFrontPolicyConfigCodec.serializeCachePolicy(xml, policy.getConfig());
            return Response.ok(xml.end("CachePolicyConfig").build(), XML)
                    .header("ETag", policy.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @PUT
    @Path("/cache-policy/{Id}")
    public Response updateCachePolicy(@PathParam("Id") String id,
                                      @HeaderParam("If-Match") String ifMatch,
                                      String body) {
        try {
            requireWellFormed(body);
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            CachePolicy policy = parseCachePolicy(body);
            policy = service.updateCachePolicy(id, ifMatch, policy);
            return Response.ok(xmlCachePolicyResponse(policy), XML)
                    .header("ETag", policy.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @DELETE
    @Path("/cache-policy/{Id}")
    public Response deleteCachePolicy(@PathParam("Id") String id,
                                      @HeaderParam("If-Match") String ifMatch) {
        try {
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            service.deleteCachePolicy(id, ifMatch);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/cache-policy")
    public Response listCachePolicies(@QueryParam("Marker") String marker,
                                      @QueryParam("MaxItems") @DefaultValue("100") int maxItems,
                                      @QueryParam("Type") String type) {
        try {
            Page<CachePolicy> page = page(
                    service.listCachePolicies(marker, paginationFetchLimit(maxItems), type),
                    maxItems, CachePolicy::getId);

            XmlBuilder xml = new XmlBuilder()
                    .start("CachePolicyList", NS)
                    .elem("NextMarker", page.nextMarker())
                    .elem("MaxItems", maxItems)
                    .elem("Quantity", page.items().size())
                    .start("Items");
            for (CachePolicy p : page.items()) {
                xml.start("CachePolicySummary")
                        .elem("Type", CloudFrontService.isManagedCachePolicy(p.getId())
                                ? "managed" : "custom")
                        .raw(xmlCachePolicyResponse(p))
                        .end("CachePolicySummary");
            }
            xml.end("Items").end("CachePolicyList");
            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── Origin Request Policies ───────────────────────────────────────────────

    @POST
    @Path("/origin-request-policy")
    public Response createOriginRequestPolicy(String body) {
        try {
            requireWellFormed(body);
            OriginRequestPolicy policy = parseOriginRequestPolicy(body);
            policy = service.createOriginRequestPolicy(policy);
            String xml = xmlOriginRequestPolicyResponse(policy);
            return Response.created(URI.create("/2020-05-31/origin-request-policy/" + policy.getId()))
                    .type(XML)
                    .header("ETag", policy.getEtag())
                    .entity(xml)
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/origin-request-policy/{Id}")
    public Response getOriginRequestPolicy(@PathParam("Id") String id) {
        try {
            OriginRequestPolicy policy = service.getOriginRequestPolicy(id);
            return Response.ok(xmlOriginRequestPolicyResponse(policy), XML)
                    .header("ETag", policy.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/origin-request-policy/{Id}/config")
    public Response getOriginRequestPolicyConfig(@PathParam("Id") String id) {
        try {
            OriginRequestPolicy policy = service.getOriginRequestPolicy(id);
            XmlBuilder xml = new XmlBuilder()
                    .start("OriginRequestPolicyConfig", NS)
                    .elem("Name", policy.getName())
                    .elem("Comment", policy.getComment() != null ? policy.getComment() : "");
            CloudFrontPolicyConfigCodec.serializeOriginRequestPolicy(xml, policy.getConfig());
            return Response.ok(xml.end("OriginRequestPolicyConfig").build(), XML)
                    .header("ETag", policy.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @PUT
    @Path("/origin-request-policy/{Id}")
    public Response updateOriginRequestPolicy(@PathParam("Id") String id,
                                              @HeaderParam("If-Match") String ifMatch,
                                              String body) {
        try {
            requireWellFormed(body);
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            OriginRequestPolicy policy = parseOriginRequestPolicy(body);
            policy = service.updateOriginRequestPolicy(id, ifMatch, policy);
            return Response.ok(xmlOriginRequestPolicyResponse(policy), XML)
                    .header("ETag", policy.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @DELETE
    @Path("/origin-request-policy/{Id}")
    public Response deleteOriginRequestPolicy(@PathParam("Id") String id,
                                              @HeaderParam("If-Match") String ifMatch) {
        try {
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            service.deleteOriginRequestPolicy(id, ifMatch);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/origin-request-policy")
    public Response listOriginRequestPolicies(@QueryParam("Marker") String marker,
                                              @QueryParam("MaxItems") @DefaultValue("100") int maxItems,
                                              @QueryParam("Type") String type) {
        try {
            Page<OriginRequestPolicy> page = page(
                    service.listOriginRequestPolicies(marker, paginationFetchLimit(maxItems), type),
                    maxItems, OriginRequestPolicy::getId);

            XmlBuilder xml = new XmlBuilder()
                    .start("OriginRequestPolicyList", NS)
                    .elem("NextMarker", page.nextMarker())
                    .elem("MaxItems", maxItems)
                    .elem("Quantity", page.items().size())
                    .start("Items");
            for (OriginRequestPolicy p : page.items()) {
                xml.start("OriginRequestPolicySummary")
                        .elem("Type", CloudFrontService.isManagedOriginRequestPolicy(p.getId())
                                ? "managed" : "custom")
                        .raw(xmlOriginRequestPolicyResponse(p))
                        .end("OriginRequestPolicySummary");
            }
            xml.end("Items").end("OriginRequestPolicyList");
            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── Response Headers Policies ─────────────────────────────────────────────

    @POST
    @Path("/response-headers-policy")
    public Response createResponseHeadersPolicy(String body) {
        try {
            requireWellFormed(body);
            ResponseHeadersPolicy policy = parseResponseHeadersPolicy(body);
            policy = service.createResponseHeadersPolicy(policy);
            String xml = xmlResponseHeadersPolicyResponse(policy);
            return Response.created(
                            URI.create("/2020-05-31/response-headers-policy/" + policy.getId()))
                    .type(XML)
                    .header("ETag", policy.getEtag())
                    .entity(xml)
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/response-headers-policy/{Id}")
    public Response getResponseHeadersPolicy(@PathParam("Id") String id) {
        try {
            ResponseHeadersPolicy policy = service.getResponseHeadersPolicy(id);
            return Response.ok(xmlResponseHeadersPolicyResponse(policy), XML)
                    .header("ETag", policy.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/response-headers-policy/{Id}/config")
    public Response getResponseHeadersPolicyConfig(@PathParam("Id") String id) {
        try {
            ResponseHeadersPolicy policy = service.getResponseHeadersPolicy(id);
            XmlBuilder builder = new XmlBuilder()
                    .start("ResponseHeadersPolicyConfig", NS)
                    .elem("Name", policy.getName())
                    .elem("Comment", policy.getComment() != null ? policy.getComment() : "");
            ResponseHeadersPolicyConfigCodec.serialize(builder, policy.getConfig());
            String xml = builder.end("ResponseHeadersPolicyConfig").build();
            return Response.ok(xml, XML).header("ETag", policy.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @PUT
    @Path("/response-headers-policy/{Id}")
    public Response updateResponseHeadersPolicy(@PathParam("Id") String id,
                                                @HeaderParam("If-Match") String ifMatch,
                                                String body) {
        try {
            requireWellFormed(body);
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            ResponseHeadersPolicy policy = parseResponseHeadersPolicy(body);
            policy = service.updateResponseHeadersPolicy(id, ifMatch, policy);
            return Response.ok(xmlResponseHeadersPolicyResponse(policy), XML)
                    .header("ETag", policy.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @DELETE
    @Path("/response-headers-policy/{Id}")
    public Response deleteResponseHeadersPolicy(@PathParam("Id") String id,
                                                @HeaderParam("If-Match") String ifMatch) {
        try {
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            service.deleteResponseHeadersPolicy(id, ifMatch);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/response-headers-policy")
    public Response listResponseHeadersPolicies(@QueryParam("Marker") String marker,
                                                @QueryParam("MaxItems") @DefaultValue("100") int maxItems,
                                                @QueryParam("Type") String type) {
        try {
            if (maxItems < 1 || maxItems > 100) {
                throw new AwsException("InvalidArgument",
                        "MaxItems must be between 1 and 100.", 400);
            }
            Page<ResponseHeadersPolicy> page = page(
                    service.listResponseHeadersPolicies(
                            marker, paginationFetchLimit(maxItems), type),
                    maxItems, ResponseHeadersPolicy::getId);

            XmlBuilder xml = new XmlBuilder()
                    .start("ResponseHeadersPolicyList", NS)
                    .start("Items");
            for (ResponseHeadersPolicy p : page.items()) {
                xml.start("ResponseHeadersPolicySummary")
                        .elem("Type", CloudFrontService.isManagedResponseHeadersPolicy(p.getId())
                                ? "managed" : "custom")
                        .raw(xmlResponseHeadersPolicyResponse(p))
                        .end("ResponseHeadersPolicySummary");
            }
            xml.end("Items")
                    .elem("MaxItems", maxItems);
            if (page.nextMarker() != null) {
                xml.elem("NextMarker", page.nextMarker());
            }
            xml.elem("Quantity", page.items().size())
                    .end("ResponseHeadersPolicyList");
            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── Origin Access Control ─────────────────────────────────────────────────

    @POST
    @Path("/origin-access-control")
    public Response createOriginAccessControl(String body) {
        try {
            requireWellFormed(body);
            OriginAccessControl oac = parseOriginAccessControl(body);
            oac = service.createOriginAccessControl(oac);
            String xml = xmlOriginAccessControlResponse(oac);
            return Response.created(URI.create("/2020-05-31/origin-access-control/" + oac.getId()))
                    .type(XML)
                    .header("ETag", oac.getEtag())
                    .entity(xml)
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/origin-access-control/{Id}")
    public Response getOriginAccessControl(@PathParam("Id") String id) {
        try {
            OriginAccessControl oac = service.getOriginAccessControl(id);
            return Response.ok(xmlOriginAccessControlResponse(oac), XML)
                    .header("ETag", oac.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/origin-access-control/{Id}/config")
    public Response getOriginAccessControlConfig(@PathParam("Id") String id) {
        try {
            OriginAccessControl oac = service.getOriginAccessControl(id);
            String xml = new XmlBuilder()
                    .start("OriginAccessControlConfig", NS)
                    .elem("Name", oac.getName())
                    .elem("Description", oac.getDescription() != null ? oac.getDescription() : "")
                    .elem("SigningProtocol", oac.getSigningProtocol())
                    .elem("SigningBehavior", oac.getSigningBehavior())
                    .elem("OriginAccessControlOriginType", oac.getOriginAccessControlOriginType())
                    .end("OriginAccessControlConfig")
                    .build();
            return Response.ok(xml, XML).header("ETag", oac.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @PUT
    @Path("/origin-access-control/{Id}/config")
    public Response updateOriginAccessControl(@PathParam("Id") String id,
                                              @HeaderParam("If-Match") String ifMatch,
                                              String body) {
        try {
            requireWellFormed(body);
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            OriginAccessControl oac = parseOriginAccessControl(body);
            oac = service.updateOriginAccessControl(id, ifMatch, oac);
            return Response.ok(xmlOriginAccessControlResponse(oac), XML)
                    .header("ETag", oac.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @DELETE
    @Path("/origin-access-control/{Id}")
    public Response deleteOriginAccessControl(@PathParam("Id") String id,
                                              @HeaderParam("If-Match") String ifMatch) {
        try {
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            service.deleteOriginAccessControl(id, ifMatch);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/origin-access-control")
    public Response listOriginAccessControls(@QueryParam("Marker") String marker,
                                             @QueryParam("MaxItems") @DefaultValue("100") int maxItems) {
        try {
            Page<OriginAccessControl> page = page(
                    service.listOriginAccessControls(marker, paginationFetchLimit(maxItems)),
                    maxItems, OriginAccessControl::getId);

            XmlBuilder xml = new XmlBuilder()
                    .start("OriginAccessControlList", NS)
                    .elem("Marker", marker != null ? marker : "")
                    .elem("NextMarker", page.nextMarker())
                    .elem("MaxItems", maxItems)
                    .elem("IsTruncated", page.truncated())
                    .elem("Quantity", page.items().size())
                    .start("Items");
            for (OriginAccessControl o : page.items()) {
                xml.raw(xmlOriginAccessControlSummary(o));
            }
            xml.end("Items").end("OriginAccessControlList");
            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── Origin Access Identity ────────────────────────────────────────────────

    @POST
    @Path("/origin-access-identity/cloudfront")
    public Response createCloudFrontOriginAccessIdentity(String body) {
        try {
            requireWellFormed(body);
            CloudFrontOriginAccessIdentity oai = parseOai(body);
            oai = service.createCloudFrontOriginAccessIdentity(oai);
            String xml = xmlOaiResponse(oai);
            return Response.created(
                            URI.create("/2020-05-31/origin-access-identity/cloudfront/" + oai.getId()))
                    .type(XML)
                    .header("ETag", oai.getEtag())
                    .entity(xml)
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/origin-access-identity/cloudfront/{Id}")
    public Response getCloudFrontOriginAccessIdentity(@PathParam("Id") String id) {
        try {
            CloudFrontOriginAccessIdentity oai = service.getCloudFrontOriginAccessIdentity(id);
            return Response.ok(xmlOaiResponse(oai), XML).header("ETag", oai.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/origin-access-identity/cloudfront/{Id}/config")
    public Response getCloudFrontOriginAccessIdentityConfig(@PathParam("Id") String id) {
        try {
            CloudFrontOriginAccessIdentity oai = service.getCloudFrontOriginAccessIdentity(id);
            String xml = new XmlBuilder()
                    .start("CloudFrontOriginAccessIdentityConfig", NS)
                    .elem("CallerReference", oai.getCallerReference())
                    .elem("Comment", oai.getComment() != null ? oai.getComment() : "")
                    .end("CloudFrontOriginAccessIdentityConfig")
                    .build();
            return Response.ok(xml, XML).header("ETag", oai.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @PUT
    @Path("/origin-access-identity/cloudfront/{Id}/config")
    public Response updateCloudFrontOriginAccessIdentity(@PathParam("Id") String id,
                                                         @HeaderParam("If-Match") String ifMatch,
                                                         String body) {
        try {
            requireWellFormed(body);
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            CloudFrontOriginAccessIdentity oai = parseOai(body);
            oai = service.updateCloudFrontOriginAccessIdentity(id, ifMatch, oai);
            return Response.ok(xmlOaiResponse(oai), XML).header("ETag", oai.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @DELETE
    @Path("/origin-access-identity/cloudfront/{Id}")
    public Response deleteCloudFrontOriginAccessIdentity(@PathParam("Id") String id,
                                                         @HeaderParam("If-Match") String ifMatch) {
        try {
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            service.deleteCloudFrontOriginAccessIdentity(id, ifMatch);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/origin-access-identity/cloudfront")
    public Response listCloudFrontOriginAccessIdentities(
            @QueryParam("Marker") String marker,
            @QueryParam("MaxItems") @DefaultValue("100") int maxItems) {
        try {
            Page<CloudFrontOriginAccessIdentity> page = page(
                    service.listCloudFrontOriginAccessIdentities(
                            marker, paginationFetchLimit(maxItems)),
                    maxItems, CloudFrontOriginAccessIdentity::getId);

            XmlBuilder xml = new XmlBuilder()
                    .start("CloudFrontOriginAccessIdentityList", NS)
                    .elem("Marker", marker != null ? marker : "")
                    .elem("NextMarker", page.nextMarker())
                    .elem("MaxItems", maxItems)
                    .elem("IsTruncated", page.truncated())
                    .elem("Quantity", page.items().size())
                    .start("Items");
            for (CloudFrontOriginAccessIdentity o : page.items()) {
                xml.start("CloudFrontOriginAccessIdentitySummary")
                        .elem("Id", o.getId())
                        .elem("S3CanonicalUserId", o.getS3CanonicalUserId())
                        .elem("Comment", o.getComment() != null ? o.getComment() : "")
                        .end("CloudFrontOriginAccessIdentitySummary");
            }
            xml.end("Items").end("CloudFrontOriginAccessIdentityList");
            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── CloudFront Functions ──────────────────────────────────────────────────

    @POST
    @Path("/function")
    public Response createFunction(String body) {
        try {
            requireWellFormed(body);
            CloudFrontFunction fn = parseFunction(body);
            fn = service.createFunction(fn, parseTags(body));
            String xml = xmlFunctionResponse(fn);
            return Response.created(URI.create("/2020-05-31/function/" + fn.getName()))
                    .type(XML)
                    .header("ETag", fn.getEtag())
                    .entity(xml)
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/function/{Name}")
    public Response getFunction(@PathParam("Name") String name,
                                @QueryParam("Stage") String stage) {
        try {
            CloudFrontFunction fn = service.describeFunction(name, stage);
            return Response.ok(functionCodeBytes(fn), OCTET_STREAM)
                    .header("ETag", fn.getEtag())
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    /**
     * GetFunction serves the function code as the response body. The code reached this emulator
     * as the base64 text of the CreateFunction or UpdateFunction FunctionCode element, so it is
     * decoded back to the bytes the caller originally encoded. The ETag header carries the
     * function's version identifier, and the media type is application/octet-stream, matching
     * the GetFunction response contract in the CloudFront API reference.
     *
     * <p>Records persisted by older Floci versions may hold plain code instead: the
     * CloudFormation provisioner once wrote the template's raw body. Those still read back
     * as their stored bytes rather than failing, and the next UpdateFunction rewrites them
     * into the uniform base64 form.
     */
    private byte[] functionCodeBytes(CloudFrontFunction fn) {
        String encoded = fn.getFunctionCode();
        if (encoded == null || encoded.isBlank()) {
            return new byte[0];
        }
        try {
            return Base64.getDecoder().decode(encoded.trim());
        } catch (IllegalArgumentException e) {
            LOG.warnv("Function {0} holds non-base64 code persisted by an older Floci version; serving it as stored",
                    fn.getName());
            return encoded.getBytes(StandardCharsets.UTF_8);
        }
    }

    @GET
    @Path("/function/{Name}/describe")
    public Response describeFunction(@PathParam("Name") String name,
                                     @QueryParam("Stage") String stage) {
        try {
            CloudFrontFunction fn = service.describeFunction(name, stage);
            return Response.ok(xmlFunctionResponse(fn), XML).header("ETag", fn.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @PUT
    @Path("/function/{Name}")
    public Response updateFunction(@PathParam("Name") String name,
                                   @HeaderParam("If-Match") String ifMatch,
                                   String body) {
        try {
            requireWellFormed(body);
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            CloudFrontFunction fn = parseFunction(body);
            fn = service.updateFunction(name, ifMatch, fn);
            return Response.ok(xmlFunctionResponse(fn), XML).header("ETtag", fn.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @POST
    @Path("/function/{Name}/publish")
    public Response publishFunction(@PathParam("Name") String name,
                                    @HeaderParam("If-Match") String ifMatch) {
        try {
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            CloudFrontFunction fn = service.publishFunction(name, ifMatch);
            return Response.ok(xmlFunctionResponse(fn), XML).header("ETag", fn.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @DELETE
    @Path("/function/{Name}")
    public Response deleteFunction(@PathParam("Name") String name,
                                   @HeaderParam("If-Match") String ifMatch) {
        try {
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            service.deleteFunction(name, ifMatch);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/function")
    public Response listFunctions(@QueryParam("Stage") String stage,
                                  @QueryParam("Marker") String marker,
                                  @QueryParam("MaxItems") @DefaultValue("100") int maxItems) {
        try {
            Page<CloudFrontFunction> page = page(
                    service.listFunctions(stage, marker, paginationFetchLimit(maxItems)),
                    maxItems, CloudFrontFunction::getName);
            XmlBuilder xml = new XmlBuilder()
                    .start("FunctionList", NS)
                    .elem("NextMarker", page.nextMarker())
                    .elem("MaxItems", maxItems)
                    .elem("Quantity", page.items().size())
                    .start("Items");
            for (CloudFrontFunction fn : page.items()) {
                xml.start("FunctionSummary")
                        .elem("Name", fn.getName())
                        .elem("Status", fn.getStatus())
                        .start("FunctionConfig")
                        .elem("Comment", fn.getComment() != null ? fn.getComment() : "")
                        .elem("Runtime", fn.getRuntime() != null ? fn.getRuntime() : "cloudfront-js-2.0");
                appendKeyValueStoreAssociations(xml, fn);
                xml.end("FunctionConfig")
                        .start("FunctionMetadata")
                        .elem("FunctionARN", service.functionArn(fn.getName()))
                        .elem("Stage", fn.getStage())
                        .elem("CreatedTime", fn.getCreatedTime() != null ? fn.getCreatedTime().toString() : "")
                        .elem("LastModifiedTime",
                                fn.getLastModifiedTime() != null ? fn.getLastModifiedTime().toString() : "")
                        .end("FunctionMetadata")
                        .end("FunctionSummary");
            }
            xml.end("Items").end("FunctionList");
            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── Key Value Stores ──────────────────────────────────────────────────────

    @POST
    @Path("/key-value-store")
    public Response createKeyValueStore(String body) {
        try {
            validateRequestXml(body, "CreateKeyValueStoreRequest");
            String name = XmlParser.extractFirst(body, "Name", null);
            String comment = XmlParser.extractFirst(body, "Comment", null);
            boolean hasImportSource = XmlParser.extractElementTree(body, "ImportSource") != null;
            Map<String, String> tags = parseTags(body);
            KeyValueStore kvs = service.createKeyValueStore(name, comment, hasImportSource);
            if (!tags.isEmpty()) {
                service.tagResource(kvs.getArn(), tags);
            }
            return Response.created(URI.create("/2020-05-31/key-value-store/" + kvs.getName()))
                    .type(XML)
                    .header("ETag", kvs.getEtag())
                    .entity(xmlKeyValueStore(kvs))
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/key-value-store/{Name}")
    public Response describeKeyValueStore(@PathParam("Name") String name) {
        try {
            KeyValueStore kvs = service.describeKeyValueStore(name);
            return Response.ok(xmlKeyValueStore(kvs), XML)
                    .header("ETag", kvs.getEtag())
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/key-value-store")
    public Response listKeyValueStores(@QueryParam("Marker") String marker,
                                       @QueryParam("Status") String status,
                                       @QueryParam("MaxItems") @DefaultValue("100") int maxItems) {
        try {
            Page<KeyValueStore> page = page(
                    service.listKeyValueStores(marker, paginationFetchLimit(maxItems), status),
                    maxItems, KeyValueStore::getName);
            XmlBuilder xml = new XmlBuilder()
                    .start("KeyValueStoreList", NS)
                    .elem("NextMarker", page.nextMarker())
                    .elem("MaxItems", maxItems)
                    .elem("Quantity", page.items().size())
                    .start("Items");
            for (KeyValueStore kvs : page.items()) {
                appendKeyValueStoreFields(xml.start("KeyValueStore"), kvs).end("KeyValueStore");
            }
            xml.end("Items").end("KeyValueStoreList");
            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @PUT
    @Path("/key-value-store/{Name}")
    public Response updateKeyValueStore(@PathParam("Name") String name,
                                        @HeaderParam("If-Match") String ifMatch,
                                        String body) {
        try {
            validateRequestXml(body, "UpdateKeyValueStoreRequest");
            KeyValueStore kvs = service.updateKeyValueStore(name, ifMatch, XmlParser.extractFirst(body, "Comment", null));
            return Response.ok(xmlKeyValueStore(kvs), XML)
                    .header("ETag", kvs.getEtag())
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @DELETE
    @Path("/key-value-store/{Name}")
    public Response deleteKeyValueStore(@PathParam("Name") String name,
                                        @HeaderParam("If-Match") String ifMatch) {
        try {
            service.deleteKeyValueStore(name, ifMatch);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── Tagging ───────────────────────────────────────────────────────────────

    @GET
    @Path("/tagging")
    public Response listTagsForResource(@QueryParam("Resource") String resource) {
        try {
            Map<String, String> tags = service.listTagsForResource(resource);
            XmlBuilder xml = new XmlBuilder()
                    .start("Tags", NS)
                    .start("Items");
            for (Map.Entry<String, String> entry : tags.entrySet()) {
                xml.start("Tag")
                        .elem("Key", entry.getKey())
                        .elem("Value", entry.getValue())
                        .end("Tag");
            }
            xml.end("Items").end("Tags");
            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @POST
    @Path("/tagging")
    public Response tagging(@QueryParam("Operation") String operation,
                            @QueryParam("Resource") String resource,
                            String body) {
        try {
            requireWellFormed(body);
            if ("Tag".equals(operation)) {
                Map<String, String> tags = parseTags(body);
                service.tagResource(resource, tags);
            } else if ("Untag".equals(operation)) {
                // The keys are the TagKeys document element's Items/Key, as the API reference models them.
                Map<String, List<String>> keys = XmlParser.valuesAt(body, List.of("Items.Key"));
                service.untagResource(resource, keys == null ? List.of() : keys.getOrDefault("Items.Key", List.of()));
            } else {
                throw new AwsException("InvalidArgument", "Unknown tagging operation.", 400);
            }
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── Continuous Deployment Policies ───────────────────────────────────────

    @POST
    @Path("/continuous-deployment-policy")
    public Response createContinuousDeploymentPolicy(String body) {
        try {
            requireWellFormed(body);
            ContinuousDeploymentPolicy policy = parseContinuousDeploymentPolicy(body);
            policy = service.createContinuousDeploymentPolicy(policy);
            String xml = xmlContinuousDeploymentPolicyResponse(policy);
            return Response.created(URI.create("/2020-05-31/continuous-deployment-policy/" + policy.getId()))
                    .type(XML)
                    .header("ETag", policy.getEtag())
                    .entity(xml)
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/continuous-deployment-policy/{Id}")
    public Response getContinuousDeploymentPolicy(@PathParam("Id") String id) {
        try {
            ContinuousDeploymentPolicy policy = service.getContinuousDeploymentPolicy(id);
            return Response.ok(xmlContinuousDeploymentPolicyResponse(policy), XML)
                    .header("ETag", policy.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @PUT
    @Path("/continuous-deployment-policy/{Id}")
    public Response updateContinuousDeploymentPolicy(@PathParam("Id") String id,
                                                      @HeaderParam("If-Match") String ifMatch,
                                                      String body) {
        try {
            requireWellFormed(body);
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            ContinuousDeploymentPolicy policy = parseContinuousDeploymentPolicy(body);
            policy = service.updateContinuousDeploymentPolicy(id, ifMatch, policy);
            return Response.ok(xmlContinuousDeploymentPolicyResponse(policy), XML)
                    .header("ETag", policy.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @DELETE
    @Path("/continuous-deployment-policy/{Id}")
    public Response deleteContinuousDeploymentPolicy(@PathParam("Id") String id,
                                                      @HeaderParam("If-Match") String ifMatch) {
        try {
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            service.deleteContinuousDeploymentPolicy(id, ifMatch);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/continuous-deployment-policy")
    public Response listContinuousDeploymentPolicies(@QueryParam("Marker") String marker,
                                                      @QueryParam("MaxItems") @DefaultValue("100") int maxItems) {
        try {
            Page<ContinuousDeploymentPolicy> page = page(
                    service.listContinuousDeploymentPolicies(
                            marker, paginationFetchLimit(maxItems)),
                    maxItems, ContinuousDeploymentPolicy::getId);
            int totalPolicies = service.listContinuousDeploymentPolicies(
                    null, Integer.MAX_VALUE).size();

            XmlBuilder xml = new XmlBuilder()
                    .start("ContinuousDeploymentPolicyList", NS)
                    .elem("NextMarker", page.nextMarker())
                    .elem("MaxItems", maxItems)
                    .elem("Quantity", totalPolicies)
                    .start("Items");
            for (ContinuousDeploymentPolicy p : page.items()) {
                xml.start("ContinuousDeploymentPolicySummary")
                        .elem("Type", "custom")
                        .raw(xmlContinuousDeploymentPolicyResponse(p))
                        .end("ContinuousDeploymentPolicySummary");
            }
            xml.end("Items").end("ContinuousDeploymentPolicyList");
            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── CopyDistribution ──────────────────────────────────────────────────────

    @POST
    @Path("/distribution/{PrimaryDistributionId}/copy")
    public Response copyDistribution(@PathParam("PrimaryDistributionId") String primaryId,
                                     @HeaderParam("If-Match") String ifMatch,
                                     String body) {
        try {
            requireWellFormed(body);
            String callerReference = XmlParser.extractFirst(body, "CallerReference", null);
            Boolean enabled = xmlBoolean(XmlParser.extractFirst(body, "Enabled", null));
            Map<String, String> tags = parseTags(body);
            Distribution dist = service.copyDistribution(primaryId, ifMatch, callerReference, enabled, tags);
            String xml = xmlDistribution(dist);
            return Response.created(URI.create("/2020-05-31/distribution/" + dist.getId()))
                    .type(XML)
                    .header("ETag", dist.getEtag())
                    .entity(xml)
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── Public Keys ───────────────────────────────────────────────────────────

    @POST
    @Path("/public-key")
    public Response createPublicKey(String body) {
        try {
            requireWellFormed(body);
            PublicKey key = parsePublicKey(body);
            key = service.createPublicKey(key);
            String xml = xmlPublicKeyResponse(key);
            return Response.created(URI.create("/2020-05-31/public-key/" + key.getId()))
                    .type(XML)
                    .header("ETag", key.getEtag())
                    .entity(xml)
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/public-key/{Id}")
    public Response getPublicKey(@PathParam("Id") String id) {
        try {
            PublicKey key = service.getPublicKey(id);
            return Response.ok(xmlPublicKeyResponse(key), XML).header("ETag", key.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/public-key/{Id}/config")
    public Response getPublicKeyConfig(@PathParam("Id") String id) {
        try {
            PublicKey key = service.getPublicKey(id);
            String xml = new XmlBuilder()
                    .start("PublicKeyConfig", NS)
                    .elem("CallerReference", key.getCallerReference() != null ? key.getCallerReference() : "")
                    .elem("Name", key.getName() != null ? key.getName() : "")
                    .elem("EncodedKey", key.getEncodedKey() != null ? key.getEncodedKey() : "")
                    .elem("Comment", key.getComment() != null ? key.getComment() : "")
                    .end("PublicKeyConfig")
                    .build();
            return Response.ok(xml, XML).header("ETag", key.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @PUT
    @Path("/public-key/{Id}/config")
    public Response updatePublicKey(@PathParam("Id") String id,
                                    @HeaderParam("If-Match") String ifMatch,
                                    String body) {
        try {
            requireWellFormed(body);
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            PublicKey key = parsePublicKey(body);
            key = service.updatePublicKey(id, ifMatch, key);
            return Response.ok(xmlPublicKeyResponse(key), XML).header("ETag", key.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @DELETE
    @Path("/public-key/{Id}")
    public Response deletePublicKey(@PathParam("Id") String id,
                                    @HeaderParam("If-Match") String ifMatch) {
        try {
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            service.deletePublicKey(id, ifMatch);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/public-key")
    public Response listPublicKeys(@QueryParam("Marker") String marker,
                                   @QueryParam("MaxItems") @DefaultValue("100") int maxItems) {
        try {
            Page<PublicKey> page = page(
                    service.listPublicKeys(marker, paginationFetchLimit(maxItems)),
                    maxItems, PublicKey::getId);

            XmlBuilder xml = new XmlBuilder()
                    .start("PublicKeyList", NS)
                    .elem("NextMarker", page.nextMarker())
                    .elem("MaxItems", maxItems)
                    .elem("Quantity", page.items().size())
                    .start("Items");
            for (PublicKey k : page.items()) {
                xml.raw(xmlPublicKeySummary(k));
            }
            xml.end("Items").end("PublicKeyList");
            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── Key Groups ────────────────────────────────────────────────────────────

    @POST
    @Path("/key-group")
    public Response createKeyGroup(String body) {
        try {
            requireWellFormed(body);
            KeyGroup group = parseKeyGroup(body);
            group = service.createKeyGroup(group);
            String xml = xmlKeyGroupResponse(group);
            return Response.created(URI.create("/2020-05-31/key-group/" + group.getId()))
                    .type(XML)
                    .header("ETag", group.getEtag())
                    .entity(xml)
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/key-group/{Id}")
    public Response getKeyGroup(@PathParam("Id") String id) {
        try {
            KeyGroup group = service.describeKeyGroup(id);
            return Response.ok(xmlKeyGroupResponse(group), XML).header("ETag", group.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/key-group/{Id}/config")
    public Response getKeyGroupConfig(@PathParam("Id") String id) {
        try {
            KeyGroup group = service.getKeyGroup(id);
            List<String> items = group.getItems() != null ? group.getItems() : List.of();
            String xml = new XmlBuilder()
                    .start("KeyGroupConfig", NS)
                    .elem("Name", group.getName() != null ? group.getName() : "")
                    .elem("Comment", group.getComment() != null ? group.getComment() : "")
                    .raw(xmlDirectItems("Items", "PublicKey", items))
                    .end("KeyGroupConfig")
                    .build();
            return Response.ok(xml, XML).header("ETag", group.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @PUT
    @Path("/key-group/{Id}")
    public Response updateKeyGroup(@PathParam("Id") String id,
                                   @HeaderParam("If-Match") String ifMatch,
                                   String body) {
        try {
            requireWellFormed(body);
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            KeyGroup group = parseKeyGroup(body);
            group = service.updateKeyGroup(id, ifMatch, group);
            return Response.ok(xmlKeyGroupResponse(group), XML).header("ETag", group.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @DELETE
    @Path("/key-group/{Id}")
    public Response deleteKeyGroup(@PathParam("Id") String id,
                                   @HeaderParam("If-Match") String ifMatch) {
        try {
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            service.deleteKeyGroup(id, ifMatch);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/key-group")
    public Response listKeyGroups(@QueryParam("Marker") String marker,
                                  @QueryParam("MaxItems") @DefaultValue("100") int maxItems) {
        try {
            Page<KeyGroup> page = page(
                    service.listKeyGroups(marker, paginationFetchLimit(maxItems)),
                    maxItems, KeyGroup::getId);

            XmlBuilder xml = new XmlBuilder()
                    .start("KeyGroupList", NS)
                    .elem("NextMarker", page.nextMarker())
                    .elem("MaxItems", maxItems)
                    .elem("Quantity", page.items().size())
                    .start("Items");
            for (KeyGroup g : page.items()) {
                xml.start("KeyGroupSummary").raw(xmlKeyGroupResponse(g)).end("KeyGroupSummary");
            }
            xml.end("Items").end("KeyGroupList");
            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── Realtime Log Configs ──────────────────────────────────────────────────

    @POST
    @Path("/realtime-log-config")
    public Response createRealtimeLogConfig(String body) {
        try {
            requireWellFormed(body);
            // Create is addressed by Name alone; the parser's ARN fallback serves Update.
            if (XmlParser.extractFirst(body, "Name", "").isEmpty()) {
                throw new AwsException("InvalidArgument", "An argument is invalid: a real-time log configuration "
                        + "is identified by its Name, so the Name must not be empty", 400);
            }
            RealtimeLogConfig cfg = parseRealtimeLogConfig(body);
            cfg = service.createRealtimeLogConfig(cfg);
            String xml = new XmlBuilder()
                    .start("CreateRealtimeLogConfigResult", NS)
                    .raw(xmlRealtimeLogConfigBody(cfg))
                    .end("CreateRealtimeLogConfigResult")
                    .build();
            return Response.created(URI.create("/2020-05-31/realtime-log-config"))
                    .type(XML)
                    .entity(xml)
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @POST
    @Path("/get-realtime-log-config")
    public Response getRealtimeLogConfig(String body) {
        try {
            requireWellFormed(body);
            String name = XmlParser.extractFirst(body, "Name", null);
            String arn = XmlParser.extractFirst(body, "ARN", null);
            RealtimeLogConfig cfg = service.getRealtimeLogConfig(name != null ? name : arn);
            String xml = new XmlBuilder()
                    .start("GetRealtimeLogConfigResult", NS)
                    .raw(xmlRealtimeLogConfigBody(cfg))
                    .end("GetRealtimeLogConfigResult")
                    .build();
            return Response.ok(xml, XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @PUT
    @Path("/realtime-log-config")
    public Response updateRealtimeLogConfig(String body) {
        try {
            requireWellFormed(body);
            RealtimeLogConfig cfg = parseRealtimeLogConfig(body);
            cfg = service.updateRealtimeLogConfig(cfg, XmlParser.extractFirst(body, "Name", null),
                    XmlParser.extractFirst(body, "ARN", null),
                    XmlParser.extractFirst(body, "SamplingRate", null) == null);
            String xml = new XmlBuilder()
                    .start("UpdateRealtimeLogConfigResult", NS)
                    .raw(xmlRealtimeLogConfigBody(cfg))
                    .end("UpdateRealtimeLogConfigResult")
                    .build();
            return Response.ok(xml, XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @POST
    @Path("/delete-realtime-log-config")
    public Response deleteRealtimeLogConfig(String body) {
        try {
            requireWellFormed(body);
            String name = XmlParser.extractFirst(body, "Name", null);
            String arn = XmlParser.extractFirst(body, "ARN", null);
            service.deleteRealtimeLogConfig(name, arn);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/realtime-log-config")
    public Response listRealtimeLogConfigs(@QueryParam("Marker") String marker,
                                           @QueryParam("MaxItems") @DefaultValue("100") int maxItems) {
        try {
            Page<RealtimeLogConfig> page = page(
                    service.listRealtimeLogConfigs(marker, paginationFetchLimit(maxItems)),
                    maxItems, RealtimeLogConfig::getName);

            XmlBuilder xml = new XmlBuilder()
                    .start("RealtimeLogConfigs", NS)
                    .elem("MaxItems", maxItems)
                    .start("Items");
            for (RealtimeLogConfig c : page.items()) {
                xml.raw(xmlRealtimeLogConfigBody(c));
            }
            xml.end("Items")
                    .elem("IsTruncated", page.truncated())
                    .elem("Marker", marker != null ? marker : "")
                    .elem("NextMarker", page.nextMarker())
                    .end("RealtimeLogConfigs");
            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── Streaming Distributions ───────────────────────────────────────────────

    @POST
    @Path("/streaming-distribution")
    public Response createStreamingDistribution(@Context UriInfo uriInfo, String body) {
        try {
            requireWellFormed(body);
            StreamingDistribution sd = parseStreamingDistribution(body);
            Map<String, String> tags = uriInfo.getQueryParameters().containsKey("WithTags")
                    ? parseTags(body) : Map.of();
            sd = service.createStreamingDistribution(sd, tags);
            String xml = xmlStreamingDistributionResponse(sd);
            return Response.created(URI.create("/2020-05-31/streaming-distribution/" + sd.getId()))
                    .type(XML)
                    .header("ETag", sd.getEtag())
                    .entity(xml)
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/streaming-distribution/{Id}")
    public Response getStreamingDistribution(@PathParam("Id") String id) {
        try {
            StreamingDistribution sd = service.getStreamingDistribution(id);
            return Response.ok(xmlStreamingDistributionResponse(sd), XML)
                    .header("ETag", sd.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/streaming-distribution/{Id}/config")
    public Response getStreamingDistributionConfig(@PathParam("Id") String id) {
        try {
            StreamingDistribution sd = service.getStreamingDistribution(id);
            String xml = xmlStreamingDistributionConfigBody(sd);
            return Response.ok(xml, XML).header("ETag", sd.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @PUT
    @Path("/streaming-distribution/{Id}/config")
    public Response updateStreamingDistribution(@PathParam("Id") String id,
                                                 @HeaderParam("If-Match") String ifMatch,
                                                 String body) {
        try {
            requireWellFormed(body);
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            StreamingDistribution sd = parseStreamingDistribution(body);
            sd = service.updateStreamingDistribution(id, ifMatch, sd);
            return Response.ok(xmlStreamingDistributionResponse(sd), XML)
                    .header("ETag", sd.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @DELETE
    @Path("/streaming-distribution/{Id}")
    public Response deleteStreamingDistribution(@PathParam("Id") String id,
                                                 @HeaderParam("If-Match") String ifMatch) {
        try {
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            service.deleteStreamingDistribution(id, ifMatch);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── Field-Level Encryption Configs ────────────────────────────────────────

    @POST
    @Path("/field-level-encryption")
    public Response createFieldLevelEncryptionConfig(String body) {
        try {
            requireWellFormed(body);
            FieldLevelEncryptionConfig cfg = parseFieldLevelEncryptionConfig(body);
            cfg = service.createFieldLevelEncryptionConfig(cfg);
            String xml = xmlFieldLevelEncryptionConfigResponse(cfg);
            return Response.created(URI.create("/2020-05-31/field-level-encryption/" + cfg.getId()))
                    .type(XML)
                    .header("ETag", cfg.getEtag())
                    .entity(xml)
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/field-level-encryption/{Id}")
    public Response getFieldLevelEncryption(@PathParam("Id") String id) {
        try {
            FieldLevelEncryptionConfig cfg = service.getFieldLevelEncryptionConfig(id);
            return Response.ok(xmlFieldLevelEncryptionConfigResponse(cfg), XML)
                    .header("ETag", cfg.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/field-level-encryption/{Id}/config")
    public Response getFieldLevelEncryptionConfig(@PathParam("Id") String id) {
        try {
            FieldLevelEncryptionConfig cfg = service.getFieldLevelEncryptionConfig(id);
            return Response.ok(withNamespace(fleConfigXml(cfg), "FieldLevelEncryptionConfig"), XML)
                    .header("ETag", cfg.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @PUT
    @Path("/field-level-encryption/{Id}/config")
    public Response updateFieldLevelEncryptionConfig(@PathParam("Id") String id,
                                                      @HeaderParam("If-Match") String ifMatch,
                                                      String body) {
        try {
            requireWellFormed(body);
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            FieldLevelEncryptionConfig cfg = parseFieldLevelEncryptionConfig(body);
            cfg = service.updateFieldLevelEncryptionConfig(id, ifMatch, cfg);
            return Response.ok(xmlFieldLevelEncryptionConfigResponse(cfg), XML)
                    .header("ETag", cfg.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @DELETE
    @Path("/field-level-encryption/{Id}")
    public Response deleteFieldLevelEncryptionConfig(@PathParam("Id") String id,
                                                      @HeaderParam("If-Match") String ifMatch) {
        try {
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            service.deleteFieldLevelEncryptionConfig(id, ifMatch);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/field-level-encryption")
    public Response listFieldLevelEncryptionConfigs(@QueryParam("Marker") String marker,
                                                     @QueryParam("MaxItems") @DefaultValue("100") int maxItems) {
        try {
            Page<FieldLevelEncryptionConfig> page = page(
                    service.listFieldLevelEncryptionConfigs(
                            marker, paginationFetchLimit(maxItems)),
                    maxItems, FieldLevelEncryptionConfig::getId);

            XmlBuilder xml = new XmlBuilder()
                    .start("FieldLevelEncryptionList", NS)
                    .elem("NextMarker", page.nextMarker())
                    .elem("MaxItems", maxItems)
                    .elem("Quantity", page.items().size())
                    .start("Items");
            for (FieldLevelEncryptionConfig c : page.items()) {
                xmlFieldLevelEncryptionSummary(xml, "FieldLevelEncryptionSummary", c.getId(),
                        c.getLastModifiedTime(), fleConfigXml(c), "FieldLevelEncryptionConfig");
            }
            xml.end("Items").end("FieldLevelEncryptionList");
            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── Field-Level Encryption Profiles ──────────────────────────────────────

    @POST
    @Path("/field-level-encryption-profile")
    public Response createFieldLevelEncryptionProfile(String body) {
        try {
            requireWellFormed(body);
            FieldLevelEncryptionProfile profile = parseFieldLevelEncryptionProfile(body);
            profile = service.createFieldLevelEncryptionProfile(profile);
            String xml = xmlFieldLevelEncryptionProfileResponse(profile);
            return Response.created(
                            URI.create("/2020-05-31/field-level-encryption-profile/" + profile.getId()))
                    .type(XML)
                    .header("ETag", profile.getEtag())
                    .entity(xml)
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/field-level-encryption-profile/{Id}")
    public Response getFieldLevelEncryptionProfile(@PathParam("Id") String id) {
        try {
            FieldLevelEncryptionProfile profile = service.describeFieldLevelEncryptionProfile(id);
            return Response.ok(xmlFieldLevelEncryptionProfileResponse(profile), XML)
                    .header("ETag", profile.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/field-level-encryption-profile/{Id}/config")
    public Response getFieldLevelEncryptionProfileConfig(@PathParam("Id") String id) {
        try {
            FieldLevelEncryptionProfile profile = service.getFieldLevelEncryptionProfile(id);
            return Response.ok(withNamespace(fleProfileConfigXml(profile), "FieldLevelEncryptionProfileConfig"), XML)
                    .header("ETag", profile.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @PUT
    @Path("/field-level-encryption-profile/{Id}/config")
    public Response updateFieldLevelEncryptionProfile(@PathParam("Id") String id,
                                                       @HeaderParam("If-Match") String ifMatch,
                                                       String body) {
        try {
            requireWellFormed(body);
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            FieldLevelEncryptionProfile profile = parseFieldLevelEncryptionProfile(body);
            profile = service.updateFieldLevelEncryptionProfile(id, ifMatch, profile);
            return Response.ok(xmlFieldLevelEncryptionProfileResponse(profile), XML)
                    .header("ETag", profile.getEtag()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @DELETE
    @Path("/field-level-encryption-profile/{Id}")
    public Response deleteFieldLevelEncryptionProfile(@PathParam("Id") String id,
                                                       @HeaderParam("If-Match") String ifMatch) {
        try {
            if (ifMatch == null || ifMatch.isEmpty()) {
                throw new AwsException("InvalidIfMatchVersion",
                        "The If-Match version is missing or not valid for the resource.", 400);
            }
            service.deleteFieldLevelEncryptionProfile(id, ifMatch);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/field-level-encryption-profile")
    public Response listFieldLevelEncryptionProfiles(@QueryParam("Marker") String marker,
                                                      @QueryParam("MaxItems") @DefaultValue("100") int maxItems) {
        try {
            Page<FieldLevelEncryptionProfile> page = page(
                    service.listFieldLevelEncryptionProfiles(
                            marker, paginationFetchLimit(maxItems)),
                    maxItems, FieldLevelEncryptionProfile::getId);

            XmlBuilder xml = new XmlBuilder()
                    .start("FieldLevelEncryptionProfileList", NS)
                    .elem("NextMarker", page.nextMarker())
                    .elem("MaxItems", maxItems)
                    .elem("Quantity", page.items().size())
                    .start("Items");
            for (FieldLevelEncryptionProfile p : page.items()) {
                xmlFieldLevelEncryptionSummary(xml, "FieldLevelEncryptionProfileSummary", p.getId(),
                        p.getLastModifiedTime(), fleProfileConfigXml(p), "FieldLevelEncryptionProfileConfig");
            }
            xml.end("Items").end("FieldLevelEncryptionProfileList");
            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── Monitoring Subscriptions ──────────────────────────────────────────────

    @POST
    @Path("/distributions/{DistributionId}/monitoring-subscription")
    public Response createMonitoringSubscription(@PathParam("DistributionId") String distributionId,
                                                  String body) {
        try {
            requireWellFormed(body);
            MonitoringSubscription sub = parseMonitoringSubscription(body);
            sub = service.createMonitoringSubscription(distributionId, sub);
            String xml = xmlMonitoringSubscriptionResponse(sub);
            return Response.ok(xml, XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/distributions/{DistributionId}/monitoring-subscription")
    public Response getMonitoringSubscription(@PathParam("DistributionId") String distributionId) {
        try {
            MonitoringSubscription sub = service.getMonitoringSubscription(distributionId);
            return Response.ok(xmlMonitoringSubscriptionResponse(sub), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @DELETE
    @Path("/distributions/{DistributionId}/monitoring-subscription")
    public Response deleteMonitoringSubscription(@PathParam("DistributionId") String distributionId) {
        try {
            service.deleteMonitoringSubscription(distributionId);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── XML builders ──────────────────────────────────────────────────────────

    private String xmlDistribution(Distribution dist) {
        return new XmlBuilder()
                .start("Distribution", NS)
                .elem("Id", dist.getId())
                .elem("ARN", dist.getArn())
                .elem("Status", dist.getStatus())
                .elem("DomainName", dist.getDomainName())
                .elem("LastModifiedTime",
                        dist.getLastModifiedTime() != null ? dist.getLastModifiedTime().toString() : "")
                .raw(xmlActiveTrustedKeyGroups(dist.getConfig()))
                .start("ActiveTrustedSigners")
                .elem("Enabled", false)
                .elem("Quantity", 0)
                .end("ActiveTrustedSigners")
                .start("DistributionConfig")
                .raw(xmlDistributionConfigBody(dist.getConfig()))
                .end("DistributionConfig")
                .end("Distribution")
                .build();
    }

    private String xmlDistributionConfigBody(DistributionConfig cfg) {
        if (cfg == null) {
            return "";
        }
        // A multi-tenant distribution has no price class, IPv6 flag, staging flag or aliases of its own, and AWS
        // leaves them out.
        boolean multiTenant = CloudFrontService.isTenantOnly(cfg);
        XmlBuilder xml = new XmlBuilder()
                .elem("CallerReference", cfg.getCallerReference() != null ? cfg.getCallerReference() : "")
                .elem("Enabled", cfg.isEnabled())
                .elem("Comment", cfg.getComment() != null ? cfg.getComment() : "")
                .elem("DefaultRootObject", cfg.getDefaultRootObject() != null ? cfg.getDefaultRootObject() : "")
                .elem("HttpVersion", cfg.getHttpVersion() != null ? cfg.getHttpVersion() : "http2")
                .elem("PriceClass", multiTenant ? null
                        : cfg.getPriceClass() != null ? cfg.getPriceClass() : "PriceClass_All")
                .elem("IsIPV6Enabled", multiTenant ? null : String.valueOf(cfg.isIPV6Enabled()))
                .elem("Staging", multiTenant ? null : String.valueOf(cfg.isStaging()))
                .elem("WebACLId", cfg.getWebAclId() != null ? cfg.getWebAclId() : "");

        List<Origin> origins = cfg.getOrigins();
        xml.raw(xmlQuantityItems("Origins", "Origin", origins != null ? origins.size() : 0,
                origins != null ? origins.stream().map(this::xmlOrigin).toList() : List.of()));
        xml.raw(xmlEmptyOriginGroups());

        xml.raw(xmlBehaviorsAndErrorResponses(cfg));

        List<String> aliases = cfg.getAliases();
        int aliasCount = aliases != null ? aliases.size() : 0;
        if (!multiTenant) {
            xml.start("Aliases").elem("Quantity", aliasCount);
            if (aliasCount > 0) {
                xml.start("Items");
                for (String a : aliases) {
                    xml.elem("CNAME", a);
                }
                xml.end("Items");
            }
            xml.end("Aliases");
        }

        xml.raw(xmlViewerCertificate(cfg.getViewerCertificate()));
        xml.raw(xmlRestrictions(cfg.getGeoRestriction()));
        xml.raw(xmlLogging(cfg.getLogging()));
        if (cfg.getTenantConfig() != null) {
            xml.raw(xmlTenantConfig(cfg.getTenantConfig()));
        }
        if (cfg.getConnectionMode() != null) {
            xml.elem("ConnectionMode", cfg.getConnectionMode());
        }

        return xml.build();
    }

    /** The members a DistributionConfig and a DistributionSummary write alike. */
    private String xmlBehaviorsAndErrorResponses(DistributionConfig cfg) {
        boolean multiTenant = CloudFrontService.isTenantOnly(cfg);
        XmlBuilder xml = new XmlBuilder();
        if (cfg.getDefaultCacheBehavior() != null) {
            xml.raw(xmlDefaultCacheBehavior(cfg.getDefaultCacheBehavior(), multiTenant));
        }
        return xml.raw(xmlCacheBehaviors(cfg.getCacheBehaviors(), multiTenant))
                .raw(xmlCustomErrorResponses(cfg.getCustomErrorResponses()))
                .build();
    }

    private String xmlCacheBehaviors(List<CacheBehavior> cacheBehaviors, boolean multiTenant) {
        int cbCount = cacheBehaviors != null ? cacheBehaviors.size() : 0;
        XmlBuilder xml = new XmlBuilder().start("CacheBehaviors").elem("Quantity", cbCount);
        if (cbCount > 0) {
            xml.start("Items");
            for (CacheBehavior cb : cacheBehaviors) {
                xml.raw(xmlCacheBehavior(cb, multiTenant));
            }
            xml.end("Items");
        }
        return xml.end("CacheBehaviors").build();
    }

    private String xmlCustomErrorResponses(List<Map<String, Object>> customErrors) {
        int cerCount = customErrors != null ? customErrors.size() : 0;
        XmlBuilder xml = new XmlBuilder().start("CustomErrorResponses").elem("Quantity", cerCount);
        if (cerCount > 0) {
            xml.start("Items");
            for (Map<String, Object> cer : customErrors) {
                xml.start("CustomErrorResponse").elem("ErrorCode", str(cer.get("ErrorCode")));
                // ResponsePagePath and ResponseCode are optional; CloudFront omits them when unset
                // rather than returning empty elements.
                String pagePath = str(cer.get("ResponsePagePath"));
                if (!pagePath.isEmpty()) {
                    xml.elem("ResponsePagePath", pagePath);
                }
                String responseCode = str(cer.get("ResponseCode"));
                if (!responseCode.isEmpty()) {
                    xml.elem("ResponseCode", responseCode);
                }
                xml.elem("ErrorCachingMinTTL", cer.get("ErrorCachingMinTTL") != null
                                ? str(cer.get("ErrorCachingMinTTL")) : "0")
                        .end("CustomErrorResponse");
            }
            xml.end("Items");
        }
        return xml.end("CustomErrorResponses").build();
    }

    private String xmlTenantConfig(DistributionConfig.TenantConfig tenantConfig) {
        XmlBuilder xml = new XmlBuilder().start("TenantConfig");
        List<DistributionConfig.ParameterDefinition> parameterDefinitions =
                tenantConfig.getParameterDefinitions();
        if (parameterDefinitions != null && !parameterDefinitions.isEmpty()) {
            xml.start("ParameterDefinitions");
            for (DistributionConfig.ParameterDefinition parameterDefinition : parameterDefinitions) {
                xml.start("member");
                if (parameterDefinition.getName() != null) {
                    xml.elem("Name", parameterDefinition.getName());
                }
                DistributionConfig.ParameterDefinitionDetails definition =
                        parameterDefinition.getDefinition();
                if (definition != null) {
                    xml.start("Definition");
                    DistributionConfig.StringSchema stringSchema = definition.getStringSchema();
                    if (stringSchema != null) {
                        xml.start("StringSchema");
                        if (stringSchema.getRequired() != null) {
                            xml.elem("Required", stringSchema.getRequired());
                        }
                        if (stringSchema.getDefaultValue() != null) {
                            xml.elem("DefaultValue", stringSchema.getDefaultValue());
                        }
                        if (stringSchema.getComment() != null) {
                            xml.elem("Comment", stringSchema.getComment());
                        }
                        xml.end("StringSchema");
                    }
                    xml.end("Definition");
                }
                xml.end("member");
            }
            xml.end("ParameterDefinitions");
        }
        return xml.end("TenantConfig").build();
    }

    /**
     * Logging is always present on a real DistributionConfig response, disabled by
     * default. Callers read it unconditionally, so omitting it when the caller did not
     * supply one leaves the member missing from every read.
     */
    private String xmlLogging(Map<String, Object> logging) {
        return new XmlBuilder()
                .start("Logging")
                .elem("Enabled", logging != null
                        && Boolean.parseBoolean(str(logging.get("Enabled"))))
                .elem("IncludeCookies", logging != null
                        && Boolean.parseBoolean(str(logging.get("IncludeCookies"))))
                .elem("Bucket", logging != null ? str(logging.get("Bucket")) : "")
                .elem("Prefix", logging != null ? str(logging.get("Prefix")) : "")
                .end("Logging")
                .build();
    }

    private String xmlEmptyOriginGroups() {
        // Presence-only OriginGroups is intentional for Terraform compatibility; round-tripping groups is deferred.
        return new XmlBuilder()
                .start(ORIGIN_GROUPS)
                .elem(QUANTITY, EMPTY_QUANTITY)
                .end(ORIGIN_GROUPS)
                .build();
    }

    private String xmlRestrictions(Map<String, Object> geoRestriction) {
        String restrictionType = DEFAULT_GEO_RESTRICTION_TYPE;
        int quantity = EMPTY_QUANTITY;
        List<String> locations = List.of();
        if (geoRestriction != null) {
            restrictionType = String.valueOf(
                    geoRestriction.getOrDefault(RESTRICTION_TYPE, DEFAULT_GEO_RESTRICTION_TYPE));
            locations = stringList(geoRestriction.get(LOCATIONS));
            quantity = parseInt(geoRestriction.get(QUANTITY), EMPTY_QUANTITY);
            if (quantity == EMPTY_QUANTITY && !locations.isEmpty()) {
                quantity = locations.size();
            }
        }

        XmlBuilder xml = new XmlBuilder()
                .start(RESTRICTIONS)
                .start(GEO_RESTRICTION)
                .elem(RESTRICTION_TYPE, restrictionType)
                .elem(QUANTITY, quantity);
        if (!locations.isEmpty()) {
            xml.start(ITEMS);
            for (String location : locations) {
                xml.elem(LOCATION, location);
            }
            xml.end(ITEMS);
        }
        return xml.end(GEO_RESTRICTION)
                .end(RESTRICTIONS)
                .build();
    }

    private List<String> stringList(Object value) {
        if (value instanceof List<?> list) {
            return list.stream().map(String::valueOf).toList();
        }
        return List.of();
    }

    private int parseInt(Object value, int defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value.toString());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private String xmlOrigin(Origin o) {
        XmlBuilder xml = new XmlBuilder()
                .start("Origin")
                .elem("Id", o.getId())
                .elem("DomainName", o.getDomainName())
                .elem("OriginPath", o.getOriginPath() != null ? o.getOriginPath() : "")
                .elem("ConnectionAttempts", o.getConnectionAttempts())
                .elem("ConnectionTimeout", o.getConnectionTimeout())
                .elem("ResponseCompletionTimeout",
                        o.getResponseCompletionTimeout() != null
                                ? o.getResponseCompletionTimeout()
                                : DEFAULT_RESPONSE_COMPLETION_TIMEOUT_SECONDS);

        if (o.getOriginAccessControlId() != null && !o.getOriginAccessControlId().isEmpty()) {
            xml.elem("OriginAccessControlId", o.getOriginAccessControlId());
        }

        Map<String, String> s3Config = o.getS3OriginConfig();
        if (s3Config != null) {
            xml.start("S3OriginConfig")
                    .elem("OriginAccessIdentity", s3Config.getOrDefault("OriginAccessIdentity", ""))
                    .end("S3OriginConfig");
        } else if (o.getCustomOriginConfig() == null) {
            xml.start("S3OriginConfig").elem("OriginAccessIdentity", "").end("S3OriginConfig");
        }

        if (o.getCustomOriginConfig() != null) {
            Map<String, Object> coc = o.getCustomOriginConfig();
            xml.start("CustomOriginConfig")
                    .elem("HTTPPort", coc.getOrDefault("HTTPPort", "80").toString())
                    .elem("HTTPSPort", coc.getOrDefault("HTTPSPort", "443").toString())
                    .elem("OriginProtocolPolicy",
                            coc.getOrDefault("OriginProtocolPolicy", "https-only").toString())
                    .elem("OriginReadTimeout", coc.getOrDefault("OriginReadTimeout",
                            CloudFrontOriginTimeouts.DEFAULT_ORIGIN_READ_TIMEOUT_SECONDS).toString())
                    .elem("OriginKeepaliveTimeout",
                            coc.getOrDefault("OriginKeepaliveTimeout",
                                    CloudFrontOriginTimeouts.DEFAULT_ORIGIN_KEEPALIVE_TIMEOUT_SECONDS)
                                    .toString())
                    .raw(xmlOriginSslProtocols(coc.get("OriginSslProtocols")))
                    .end("CustomOriginConfig");
        }

        List<Map<String, String>> customHeaders = o.getCustomHeaders();
        int customHeaderCount = customHeaders == null ? 0 : customHeaders.size();
        xml.start("CustomHeaders")
                .elem("Quantity", customHeaderCount);
        if (customHeaderCount > 0) {
            xml.start("Items");
            for (Map<String, String> header : customHeaders) {
                xml.start("OriginCustomHeader")
                        .elem("HeaderName", header.getOrDefault("HeaderName", ""))
                        .elem("HeaderValue", header.getOrDefault("HeaderValue", ""))
                        .end("OriginCustomHeader");
            }
            xml.end("Items");
        }
        xml.end("CustomHeaders");

        xml.end("Origin");
        return xml.build();
    }

    private String xmlDefaultCacheBehavior(DefaultCacheBehavior dcb, boolean multiTenant) {
        XmlBuilder xml = new XmlBuilder()
                .start("DefaultCacheBehavior")
                .elem("TargetOriginId", dcb.getTargetOriginId())
                .elem("ViewerProtocolPolicy",
                        dcb.getViewerProtocolPolicy() != null ? dcb.getViewerProtocolPolicy() : "redirect-to-https")
                .elem("CachePolicyId", dcb.getCachePolicyId())
                .elem("OriginRequestPolicyId", dcb.getOriginRequestPolicyId())
                .elem("ResponseHeadersPolicyId", dcb.getResponseHeadersPolicyId())
                .elem("FieldLevelEncryptionId",
                        dcb.getFieldLevelEncryptionId() != null ? dcb.getFieldLevelEncryptionId() : "")
                .elem("RealtimeLogConfigArn", dcb.getRealtimeLogConfigArn())
                .elem("Compress", dcb.isCompress())
                .elem("SmoothStreaming", dcb.isSmoothStreaming());

        xml.raw(xmlCacheBehaviorTtls(dcb.getMinTTL(), dcb.getDefaultTTL(), dcb.getMaxTTL()));

        xml.raw(xmlTrustedSigners());
        xml.raw(xmlTrustedKeyGroups(
                dcb.isTrustedKeyGroupsEnabled(), dcb.getTrustedKeyGroups()));

        xml.raw(xmlAllowedMethods(dcb.getAllowedMethods(), dcb.getCachedMethods()));
        xml.raw(xmlCacheBehaviorForwardedValues(dcb.getCachePolicyId(), dcb.getForwardedValues(), multiTenant));

        xml.raw(xmlFunctionAssociations(dcb.getFunctionAssociations()));
        xml.raw(xmlLambdaFunctionAssociations(dcb.getLambdaFunctionAssociations()));

        xml.end("DefaultCacheBehavior");
        return xml.build();
    }

    private String xmlCacheBehavior(CacheBehavior cb, boolean multiTenant) {
        XmlBuilder xml = new XmlBuilder()
                .start("CacheBehavior")
                .elem("PathPattern", cb.getPathPattern())
                .elem("TargetOriginId", cb.getTargetOriginId())
                .elem("ViewerProtocolPolicy",
                        cb.getViewerProtocolPolicy() != null ? cb.getViewerProtocolPolicy() : "redirect-to-https")
                .elem("CachePolicyId", cb.getCachePolicyId())
                .elem("OriginRequestPolicyId", cb.getOriginRequestPolicyId())
                .elem("ResponseHeadersPolicyId", cb.getResponseHeadersPolicyId())
                .elem("FieldLevelEncryptionId",
                        cb.getFieldLevelEncryptionId() != null ? cb.getFieldLevelEncryptionId() : "")
                .elem("RealtimeLogConfigArn", cb.getRealtimeLogConfigArn())
                .elem("Compress", cb.isCompress())
                .elem("SmoothStreaming", cb.isSmoothStreaming());

        xml.raw(xmlCacheBehaviorTtls(cb.getMinTTL(), cb.getDefaultTTL(), cb.getMaxTTL()));

        xml.raw(xmlTrustedSigners());
        xml.raw(xmlTrustedKeyGroups(
                cb.isTrustedKeyGroupsEnabled(), cb.getTrustedKeyGroups()));

        xml.raw(xmlAllowedMethods(cb.getAllowedMethods(), cb.getCachedMethods()));
        xml.raw(xmlCacheBehaviorForwardedValues(cb.getCachePolicyId(), cb.getForwardedValues(), multiTenant));

        xml.raw(xmlFunctionAssociations(cb.getFunctionAssociations()));
        xml.raw(xmlLambdaFunctionAssociations(cb.getLambdaFunctionAssociations()));

        xml.end("CacheBehavior");
        return xml.build();
    }

    private String xmlLambdaFunctionAssociations(List<Map<String, Object>> associations) {
        List<Map<String, Object>> list = associations != null ? associations : List.of();
        XmlBuilder xml = new XmlBuilder()
                .start("LambdaFunctionAssociations")
                .elem("Quantity", list.size());
        if (!list.isEmpty()) {
            xml.start("Items");
            for (Map<String, Object> a : list) {
                xml.start("LambdaFunctionAssociation")
                        .elem("LambdaFunctionARN", str(a.get("LambdaFunctionARN")))
                        .elem("EventType", str(a.get("EventType")))
                        .elem("IncludeBody", Boolean.TRUE.equals(a.get("IncludeBody")))
                        .end("LambdaFunctionAssociation");
            }
            xml.end("Items");
        }
        return xml.end("LambdaFunctionAssociations").build();
    }

    private String xmlFunctionAssociations(List<Map<String, String>> associations) {
        List<Map<String, String>> list = associations != null ? associations : List.of();
        XmlBuilder xml = new XmlBuilder()
                .start("FunctionAssociations")
                .elem("Quantity", list.size());
        if (!list.isEmpty()) {
            xml.start("Items");
            for (Map<String, String> a : list) {
                xml.start("FunctionAssociation")
                        .elem("FunctionARN", str(a.get("FunctionARN")))
                        .elem("EventType", str(a.get("EventType")))
                        .end("FunctionAssociation");
            }
            xml.end("Items");
        }
        return xml.end("FunctionAssociations").build();
    }

    private String xmlTrustedKeyGroups(
            boolean enabled, List<String> trustedKeyGroups) {
        List<String> keyGroups = trustedKeyGroups != null ? trustedKeyGroups : List.of();
        XmlBuilder xml = new XmlBuilder()
                .start("TrustedKeyGroups")
                .elem("Enabled", enabled)
                .elem("Quantity", keyGroups.size());
        if (!keyGroups.isEmpty()) {
            xml.start("Items");
            for (String keyGroup : keyGroups) {
                xml.elem("KeyGroup", keyGroup);
            }
            xml.end("Items");
        }
        return xml.end("TrustedKeyGroups").build();
    }

    // AWS always echoes a (usually empty) TrustedSigners object in every cache behavior. Floci models
    // only the modern TrustedKeyGroups, but the Terraform AWS provider reads TrustedSigners.Items with
    // no nil guard, so an omitted object segfaults it on read-back. Emit the disabled form AWS returns.
    private String xmlTrustedSigners() {
        return new XmlBuilder()
                .start("TrustedSigners")
                .elem("Enabled", false)
                .elem("Quantity", 0)
                .end("TrustedSigners")
                .build();
    }

    // A custom origin must carry OriginSslProtocols. Floci did not echo it, and the Terraform AWS
    // provider flattens CustomOriginConfig.OriginSslProtocols.Items with no nil guard, so an omitted
    // element segfaults it on distribution read-back. Round-trip the submitted protocols, defaulting
    // to the form AWS returns when the client sends none.
    private String xmlOriginSslProtocols(Object protocols) {
        List<String> list = stringList(protocols);
        if (list.isEmpty()) {
            list = List.of("TLSv1.2");
        }
        XmlBuilder xml = new XmlBuilder()
                .start("OriginSslProtocols")
                .elem("Quantity", list.size())
                .start("Items");
        for (String protocol : list) {
            xml.elem("SslProtocol", protocol);
        }
        return xml.end("Items").end("OriginSslProtocols").build();
    }

    // DefaultTTL and MaxTTL are optional, and 0 is a meaningful value (the usual "do not cache" with
    // forwarded_values), so presence has to be tracked separately from the value. Treating 0 as unset
    // drops an explicit default_ttl = 0 from the read-back and the provider then sees a permanent diff.
    private String xmlCacheBehaviorTtls(Long minTtl, Long defaultTtl, Long maxTtl) {
        XmlBuilder xml = new XmlBuilder().elem("MinTTL", minTtl != null ? minTtl : 0L);
        if (defaultTtl != null) {
            xml.elem("DefaultTTL", defaultTtl);
        }
        if (maxTtl != null) {
            xml.elem("MaxTTL", maxTtl);
        }
        return xml.build();
    }

    // When a cache behavior uses the legacy (non-cache-policy) form, AWS echoes a full ForwardedValues
    // object. Floci dropped it, so the provider's read either lost the config or, on newer provider
    // versions, dereferenced the missing object. Emit the submitted values in the shape AWS returns.
    // A multi-tenant distribution can't have the legacy form, so it gets none: echoing one would make
    // the config it reads back one its update refuses.
    private String xmlCacheBehaviorForwardedValues(String cachePolicyId, Map<String, Object> forwardedValues,
                                                   boolean multiTenant) {
        if (multiTenant || cachePolicyId != null && !cachePolicyId.isEmpty()) {
            return "";
        }
        boolean queryString = forwardedValues != null
                && Boolean.TRUE.equals(forwardedValues.get("QueryString"));
        Object forward = forwardedValues != null ? forwardedValues.get("CookiesForward") : null;
        XmlBuilder xml = new XmlBuilder()
                .start("ForwardedValues")
                .elem("QueryString", queryString)
                .start("Cookies")
                .elem("Forward", forward != null ? forward.toString() : "none");
        xml.raw(xmlForwardedNames("WhitelistedNames", "Name",
                forwardedValuesList(forwardedValues, "CookieNames")));
        xml.end("Cookies");
        xml.raw(xmlForwardedNames("Headers", "Name",
                forwardedValuesList(forwardedValues, "Headers")));
        xml.raw(xmlForwardedNames("QueryStringCacheKeys", "Name",
                forwardedValuesList(forwardedValues, "QueryStringCacheKeys")));
        return xml.end("ForwardedValues").build();
    }

    @SuppressWarnings("unchecked")
    private static List<String> forwardedValuesList(Map<String, Object> forwardedValues, String key) {
        Object value = forwardedValues != null ? forwardedValues.get(key) : null;
        return value instanceof List<?> list ? (List<String>) list : List.of();
    }

    // Whitelisted cookie names, forwarded headers and query-string cache keys are Quantity/Items pairs.
    // Echoing a bare Quantity 0 loses whatever the client whitelisted, so the provider reads the lists
    // back empty and diffs on every plan. AWS omits Items entirely when the quantity is zero.
    private String xmlForwardedNames(String wrapper, String itemName, List<String> names) {
        XmlBuilder xml = new XmlBuilder().start(wrapper).elem("Quantity", names.size());
        if (!names.isEmpty()) {
            xml.start("Items");
            for (String name : names) {
                xml.elem(itemName, name);
            }
            xml.end("Items");
        }
        return xml.end(wrapper).build();
    }

    private String xmlActiveTrustedKeyGroups(DistributionConfig config) {
        List<KeyGroup> groups = service.activeTrustedKeyGroups(config);
        XmlBuilder xml = new XmlBuilder()
                .start("ActiveTrustedKeyGroups")
                .elem("Enabled", !groups.isEmpty())
                .elem("Quantity", groups.size());
        if (!groups.isEmpty()) {
            xml.start("Items");
            for (KeyGroup group : groups) {
                List<String> keyPairIds =
                        group.getItems() != null ? group.getItems() : List.of();
                xml.start("KeyGroup")
                        .elem("KeyGroupId", group.getId())
                        .start("KeyPairIds")
                        .elem("Quantity", keyPairIds.size());
                if (!keyPairIds.isEmpty()) {
                    xml.start("Items");
                    for (String keyPairId : keyPairIds) {
                        xml.elem("KeyPairId", keyPairId);
                    }
                    xml.end("Items");
                }
                xml.end("KeyPairIds").end("KeyGroup");
            }
            xml.end("Items");
        }
        return xml.end("ActiveTrustedKeyGroups").build();
    }

    /**
     * A config carrying no viewer certificate reads as the certificate CloudFront serves its own
     * domain name with, and the security policy that comes with it is
     * {@code TLSv1}: {@code MinimumProtocolVersion}'s entry says CloudFront "automatically sets the
     * security policy to TLSv1 regardless of the value that you set here" when
     * {@code CloudFrontDefaultCertificate} is true, and {@link CloudFrontService} stores that same
     * value for a request that sets the member itself.
     */
    private String xmlViewerCertificate(Map<String, String> vc) {
        XmlBuilder xml = new XmlBuilder().start("ViewerCertificate");
        if (vc != null && !vc.isEmpty()) {
            for (Map.Entry<String, String> entry : vc.entrySet()) {
                xml.elem(entry.getKey(), entry.getValue());
            }
        } else {
            xml.elem("CloudFrontDefaultCertificate", "true")
                    .elem("MinimumProtocolVersion",
                            CloudFrontService.DEFAULT_CERTIFICATE_PROTOCOL_VERSION);
        }
        xml.end("ViewerCertificate");
        return xml.build();
    }

    private String xmlDistributionSummary(Distribution d) {
        DistributionConfig cfg = d.getConfig();
        XmlBuilder xml = new XmlBuilder()
                .start("DistributionSummary")
                .elem("Id", d.getId())
                .elem("ARN", d.getArn())
                .elem("Status", d.getStatus())
                .elem("DomainName", d.getDomainName())
                .elem("LastModifiedTime",
                        d.getLastModifiedTime() != null ? d.getLastModifiedTime().toString() : "")
                .elem("Comment", d.getConfig() != null && d.getConfig().getComment() != null
                        ? d.getConfig().getComment() : "")
                .elem("Enabled", d.getConfig() != null && d.getConfig().isEnabled())
                .elem("HttpVersion", d.getConfig() != null && d.getConfig().getHttpVersion() != null
                        ? d.getConfig().getHttpVersion() : "http2")
                .elem("PriceClass", d.getConfig() != null && d.getConfig().getPriceClass() != null
                        ? d.getConfig().getPriceClass() : "PriceClass_All")
                .elem("IsIPV6Enabled", d.getConfig() != null && d.getConfig().isIPV6Enabled())
                .elem("Staging", cfg != null && cfg.isStaging() && !CloudFrontService.isTenantOnly(cfg))
                .elem("WebACLId", cfg != null && cfg.getWebAclId() != null
                        ? cfg.getWebAclId() : "");

        List<Origin> origins = cfg != null ? cfg.getOrigins() : null;
        xml.raw(xmlQuantityItems("Origins", "Origin",
                origins != null ? origins.size() : 0,
                origins != null ? origins.stream().map(this::xmlOrigin).toList()
                        : List.of()));
        xml.raw(xmlEmptyOriginGroups());

        xml.raw(xmlBehaviorsAndErrorResponses(cfg != null ? cfg : new DistributionConfig()));

        List<String> aliases = cfg != null ? cfg.getAliases() : null;
        int aliasCount = aliases != null ? aliases.size() : 0;
        xml.start("Aliases").elem("Quantity", aliasCount);
        if (aliasCount > 0) {
            xml.start("Items");
            for (String a : aliases) {
                xml.elem("CNAME", a);
            }
            xml.end("Items");
        }
        xml.end("Aliases");

        xml.raw(xmlViewerCertificate(cfg != null ? cfg.getViewerCertificate() : null));
        xml.raw(xmlRestrictions(cfg != null ? cfg.getGeoRestriction() : null));
        if (cfg != null && cfg.getConnectionMode() != null) {
            xml.elem("ConnectionMode", cfg.getConnectionMode());
        }

        xml.end("DistributionSummary");
        return xml.build();
    }

    private String xmlInvalidation(Invalidation inv) {
        return new XmlBuilder()
                .start("Invalidation", NS)
                .raw(xmlInvalidationBody(inv))
                .end("Invalidation")
                .build();
    }

    private String xmlInvalidationBody(Invalidation inv) {
        XmlBuilder xml = new XmlBuilder()
                .elem("Id", inv.getId())
                .elem("Status", inv.getStatus())
                .elem("CreateTime", inv.getCreateTime() != null ? inv.getCreateTime().toString() : "")
                .start("InvalidationBatch");
        List<String> paths = inv.getPaths();
        int pathCount = paths != null ? paths.size() : 0;
        xml.start("Paths").elem("Quantity", pathCount);
        if (pathCount > 0) {
            xml.start("Items");
            for (String p : paths) {
                xml.elem("Path", p);
            }
            xml.end("Items");
        }
        xml.end("Paths")
                .elem("CallerReference", inv.getCallerReference() != null ? inv.getCallerReference() : "")
                .end("InvalidationBatch");
        return xml.build();
    }

    private String xmlCachePolicyResponse(CachePolicy policy) {
        XmlBuilder xml = new XmlBuilder()
                .start("CachePolicy")
                .elem("Id", policy.getId())
                .elem("LastModifiedTime",
                        policy.getLastModifiedTime() != null ? policy.getLastModifiedTime().toString() : "")
                .start("CachePolicyConfig")
                .elem("Name", policy.getName())
                .elem("Comment", policy.getComment() != null ? policy.getComment() : "");
        CloudFrontPolicyConfigCodec.serializeCachePolicy(xml, policy.getConfig());
        return xml.end("CachePolicyConfig")
                .end("CachePolicy")
                .build();
    }

    private String xmlOriginRequestPolicyResponse(OriginRequestPolicy policy) {
        XmlBuilder xml = new XmlBuilder()
                .start("OriginRequestPolicy")
                .elem("Id", policy.getId())
                .elem("LastModifiedTime",
                        policy.getLastModifiedTime() != null ? policy.getLastModifiedTime().toString() : "")
                .start("OriginRequestPolicyConfig")
                .elem("Name", policy.getName())
                .elem("Comment", policy.getComment() != null ? policy.getComment() : "");
        CloudFrontPolicyConfigCodec.serializeOriginRequestPolicy(xml, policy.getConfig());
        return xml.end("OriginRequestPolicyConfig")
                .end("OriginRequestPolicy")
                .build();
    }

    private String xmlResponseHeadersPolicyResponse(ResponseHeadersPolicy policy) {
        XmlBuilder xml = new XmlBuilder()
                .start("ResponseHeadersPolicy")
                .elem("Id", policy.getId())
                .elem("LastModifiedTime",
                        policy.getLastModifiedTime() != null ? policy.getLastModifiedTime().toString() : "")
                .start("ResponseHeadersPolicyConfig")
                .elem("Name", policy.getName())
                .elem("Comment", policy.getComment() != null ? policy.getComment() : "");
        ResponseHeadersPolicyConfigCodec.serialize(xml, policy.getConfig());
        return xml.end("ResponseHeadersPolicyConfig")
                .end("ResponseHeadersPolicy")
                .build();
    }

    private String xmlOriginAccessControlResponse(OriginAccessControl oac) {
        return new XmlBuilder()
                .start("OriginAccessControl")
                .elem("Id", oac.getId())
                .start("OriginAccessControlConfig")
                .elem("Name", oac.getName())
                .elem("Description", oac.getDescription() != null ? oac.getDescription() : "")
                .elem("SigningProtocol", oac.getSigningProtocol())
                .elem("SigningBehavior", oac.getSigningBehavior())
                .elem("OriginAccessControlOriginType", oac.getOriginAccessControlOriginType())
                .end("OriginAccessControlConfig")
                .end("OriginAccessControl")
                .build();
    }

    private String xmlOriginAccessControlSummary(OriginAccessControl oac) {
        return new XmlBuilder()
                .start("OriginAccessControlSummary")
                .elem("Id", oac.getId())
                .elem("Name", oac.getName())
                .elem("Description", oac.getDescription() != null ? oac.getDescription() : "")
                .elem("SigningProtocol", oac.getSigningProtocol())
                .elem("SigningBehavior", oac.getSigningBehavior())
                .elem("OriginAccessControlOriginType", oac.getOriginAccessControlOriginType())
                .elem("LastModifiedTime",
                        oac.getLastModifiedTime() != null ? oac.getLastModifiedTime().toString() : "")
                .end("OriginAccessControlSummary")
                .build();
    }

    private String xmlOaiResponse(CloudFrontOriginAccessIdentity oai) {
        return new XmlBuilder()
                .start("CloudFrontOriginAccessIdentity")
                .elem("Id", oai.getId())
                .elem("S3CanonicalUserId", oai.getS3CanonicalUserId())
                .start("CloudFrontOriginAccessIdentityConfig")
                .elem("CallerReference", oai.getCallerReference())
                .elem("Comment", oai.getComment() != null ? oai.getComment() : "")
                .end("CloudFrontOriginAccessIdentityConfig")
                .end("CloudFrontOriginAccessIdentity")
                .build();
    }

    private String xmlFunctionResponse(CloudFrontFunction fn) {
        XmlBuilder xml = new XmlBuilder()
                .start("FunctionSummary")
                .elem("Name", fn.getName())
                .elem("Status", fn.getStatus())
                .start("FunctionConfig")
                .elem("Comment", fn.getComment() != null ? fn.getComment() : "")
                .elem("Runtime", fn.getRuntime() != null ? fn.getRuntime() : "cloudfront-js-2.0");
        appendKeyValueStoreAssociations(xml, fn);
        return xml.end("FunctionConfig")
                .start("FunctionMetadata")
                .elem("FunctionARN", service.functionArn(fn.getName()))
                .elem("Stage", fn.getStage())
                .elem("CreatedTime", fn.getCreatedTime() != null ? fn.getCreatedTime().toString() : "")
                .elem("LastModifiedTime",
                        fn.getLastModifiedTime() != null ? fn.getLastModifiedTime().toString() : "")
                .end("FunctionMetadata")
                .end("FunctionSummary")
                .build();
    }

    private static void appendKeyValueStoreAssociations(XmlBuilder xml, CloudFrontFunction fn) {
        List<String> arns = fn.getKeyValueStoreArns();
        if (arns == null || arns.isEmpty()) {
            return;
        }
        xml.start("KeyValueStoreAssociations").elem("Quantity", arns.size()).start("Items");
        for (String arn : arns) {
            xml.start("KeyValueStoreAssociation").elem("KeyValueStoreARN", arn).end("KeyValueStoreAssociation");
        }
        xml.end("Items").end("KeyValueStoreAssociations");
    }

    private String xmlKeyValueStore(KeyValueStore kvs) {
        return appendKeyValueStoreFields(new XmlBuilder().start("KeyValueStore", NS), kvs)
                .end("KeyValueStore")
                .build();
    }

    private static XmlBuilder appendKeyValueStoreFields(XmlBuilder xml, KeyValueStore kvs) {
        return xml.elem("Name", kvs.getName())
                .elem("Id", kvs.getId())
                .elem("Comment", kvs.getComment() != null ? kvs.getComment() : "")
                .elem("ARN", kvs.getArn())
                .elem("Status", kvs.getStatus())
                .elem("LastModifiedTime",
                        kvs.getLastModifiedTime() != null ? kvs.getLastModifiedTime().toString() : "");
    }

    /** Renders a possibly-null value as a string, using the empty string for {@code null}. */
    private static String str(Object value) {
        return value != null ? value.toString() : "";
    }

    // AllowedMethods.CachedMethods is a nested Quantity/Items pair, not a sibling of AllowedMethods
    // itself. Terraform's aws_cloudfront_distribution requires both allowed_methods and
    // cached_methods on every cache behavior, so omitting this sub-object is a permanent diff.
    private String xmlAllowedMethods(List<String> allowedMethods, List<String> cachedMethods) {
        List<String> allowed = allowedMethods == null || allowedMethods.isEmpty()
                ? List.of("GET", "HEAD") : allowedMethods;
        XmlBuilder xml = new XmlBuilder().start("AllowedMethods").elem("Quantity", allowed.size());
        xml.start("Items");
        for (String method : allowed) {
            xml.elem("Method", method);
        }
        xml.end("Items");
        if (cachedMethods != null && !cachedMethods.isEmpty()) {
            xml.start("CachedMethods").elem("Quantity", cachedMethods.size()).start("Items");
            for (String method : cachedMethods) {
                xml.elem("Method", method);
            }
            xml.end("Items").end("CachedMethods");
        }
        return xml.end("AllowedMethods").build();
    }

    private String xmlQuantityItems(String wrapper, String itemTag, int count, List<String> items) {
        XmlBuilder xml = new XmlBuilder().start(wrapper).elem("Quantity", count);
        if (count > 0 && items != null && !items.isEmpty()) {
            xml.start("Items");
            for (String item : items) {
                xml.raw(item);
            }
            xml.end("Items");
        }
        xml.end(wrapper);
        return xml.build();
    }

    private String xmlDirectItems(String wrapper, String itemTag, List<String> items) {
        XmlBuilder xml = new XmlBuilder().start(wrapper);
        for (String item : items) {
            xml.elem(itemTag, item);
        }
        return xml.end(wrapper).build();
    }

    private static int paginationFetchLimit(int maxItems) {
        return maxItems > 0 && maxItems < Integer.MAX_VALUE ? maxItems + 1 : maxItems;
    }

    private static <T> Page<T> page(List<T> candidates, int maxItems,
                                    Function<T, String> markerFunction) {
        boolean truncated = maxItems > 0 && candidates.size() > maxItems;
        List<T> items = truncated ? candidates.subList(0, maxItems) : candidates;
        String nextMarker = truncated && !items.isEmpty()
                ? markerFunction.apply(items.get(items.size() - 1)) : null;
        return new Page<>(items, truncated, nextMarker);
    }

    private record Page<T>(List<T> items, boolean truncated, String nextMarker) {}

    private Response xmlErrorResponse(AwsException e) {
        String xml = new XmlBuilder()
                .start("ErrorResponse", NS)
                .start("Error")
                .elem("Type", "Client")
                .elem("Code", e.getErrorCode())
                // AWS omits the element for an empty message (botocore reads it back as "")
                .elem("Message", e.getMessage().isEmpty() ? null : e.getMessage())
                .end("Error")
                .elem("RequestId", "00000000-0000-0000-0000-000000000000")
                .end("ErrorResponse")
                .build();
        return Response.status(e.getHttpStatus()).type(XML).entity(xml).build();
    }

    // ── Request parsers ───────────────────────────────────────────────────────

    private DistributionConfig parseDistributionConfig(String body) {
        Map<String, String> values =
                parseDistributionConfigTopLevelValues(body);
        DistributionConfig cfg = new DistributionConfig();
        cfg.setCallerReference(values.get("CallerReference"));
        cfg.setEnabled("true".equalsIgnoreCase(
                values.getOrDefault("Enabled", "true")));
        cfg.setComment(values.getOrDefault("Comment", ""));
        cfg.setDefaultRootObject(
                values.getOrDefault("DefaultRootObject", ""));
        cfg.setHttpVersion(values.getOrDefault("HttpVersion", "http2"));
        cfg.setPriceClass(
                values.getOrDefault("PriceClass", "PriceClass_All"));
        cfg.setIPV6Enabled("true".equalsIgnoreCase(
                values.getOrDefault("IsIPV6Enabled", "true")));
        CloudFrontService.refuseIpv6OnAMultiTenantDistribution(
                values.get("ConnectionMode"), values.get("IsIPV6Enabled"));
        cfg.setWebAclId(values.containsKey("WebACLId")
                ? values.get("WebACLId") : values.get("WebAclId"));
        cfg.setContinuousDeploymentPolicyId(
                values.get("ContinuousDeploymentPolicyId"));
        cfg.setStaging("true".equalsIgnoreCase(
                values.getOrDefault("Staging", "false")));
        cfg.setConnectionMode(values.get("ConnectionMode"));

        cfg.setOrigins(parseOrigins(body));
        cfg.setDefaultCacheBehavior(parseDefaultCacheBehavior(body));
        cfg.setCacheBehaviors(parseCacheBehaviors(body));
        cfg.setAliases(parseAliases(body));
        cfg.setViewerCertificate(parseViewerCertificate(body));
        cfg.setCustomErrorResponses(parseCustomErrorResponses(body));
        cfg.setGeoRestriction(parseGeoRestriction(body));
        cfg.setLogging(parseLogging(body));
        cfg.setTenantConfig(parseTenantConfig(body));

        return cfg;
    }

    private DistributionConfig.TenantConfig parseTenantConfig(String body) {
        if (body == null || body.isEmpty()) {
            return null;
        }

        XMLStreamReader reader = null;
        try {
            reader = XmlParser.newStreamReader(body);
            DistributionConfig.TenantConfig tenantConfig = null;
            DistributionConfig.ParameterDefinition parameterDefinition = null;
            DistributionConfig.ParameterDefinitionDetails definition = null;
            DistributionConfig.StringSchema stringSchema = null;
            List<DistributionConfig.ParameterDefinition> parameterDefinitions = null;
            int tenantDepth = 0;
            int definitionsDepth = -1;
            int memberDepth = -1;
            int definitionDepth = -1;
            int stringSchemaDepth = -1;
            int captureDepth = -1;
            boolean definitionsSeen = false;
            String captureField = null;
            StringBuilder captureText = new StringBuilder();

            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    String localName = reader.getLocalName();
                    if (tenantDepth == 0) {
                        if ("TenantConfig".equals(localName)) {
                            tenantConfig = new DistributionConfig.TenantConfig();
                            tenantDepth = 1;
                        }
                        continue;
                    }

                    if (tenantDepth == MAX_TENANT_CONFIG_DEPTH) {
                        throw invalidTenantConfig(
                                "TenantConfig exceeds the maximum supported nesting depth.");
                    }
                    int parentDepth = tenantDepth;
                    tenantDepth++;

                    if (parentDepth == 1 && "ParameterDefinitions".equals(localName)
                            && !definitionsSeen) {
                        definitionsSeen = true;
                        definitionsDepth = tenantDepth;
                        parameterDefinitions = new ArrayList<>();
                        tenantConfig.setParameterDefinitions(parameterDefinitions);
                    } else if (parentDepth == definitionsDepth && "member".equals(localName)) {
                        if (parameterDefinitions.size() == MAX_TENANT_PARAMETER_DEFINITIONS) {
                            throw invalidTenantConfig(
                                    "TenantConfig supports at most "
                                            + MAX_TENANT_PARAMETER_DEFINITIONS
                                            + " parameter definitions.");
                        }
                        parameterDefinition = new DistributionConfig.ParameterDefinition();
                        parameterDefinitions.add(parameterDefinition);
                        memberDepth = tenantDepth;
                    } else if (parentDepth == memberDepth && "Name".equals(localName)) {
                        captureField = "Name";
                        captureDepth = tenantDepth;
                        captureText.setLength(0);
                    } else if (parentDepth == memberDepth && "Definition".equals(localName)) {
                        definition = new DistributionConfig.ParameterDefinitionDetails();
                        parameterDefinition.setDefinition(definition);
                        definitionDepth = tenantDepth;
                    } else if (parentDepth == definitionDepth && "StringSchema".equals(localName)) {
                        stringSchema = new DistributionConfig.StringSchema();
                        definition.setStringSchema(stringSchema);
                        stringSchemaDepth = tenantDepth;
                    } else if (parentDepth == stringSchemaDepth
                            && ("Required".equals(localName)
                            || "DefaultValue".equals(localName)
                            || "Comment".equals(localName))) {
                        captureField = localName;
                        captureDepth = tenantDepth;
                        captureText.setLength(0);
                    }
                } else if (event == XMLStreamConstants.CHARACTERS
                        || event == XMLStreamConstants.CDATA) {
                    if (captureDepth == tenantDepth) {
                        captureText.append(reader.getText());
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    if (tenantDepth == 0) {
                        continue;
                    }
                    if (captureDepth == tenantDepth) {
                        String value = captureText.toString();
                        switch (captureField) {
                            case "Name" -> parameterDefinition.setName(value.trim());
                            case "Required" -> stringSchema.setRequired(xmlBoolean(value.trim()));
                            case "DefaultValue" -> stringSchema.setDefaultValue(value);
                            case "Comment" -> stringSchema.setComment(value);
                            default -> {
                            }
                        }
                        captureField = null;
                        captureDepth = -1;
                    }
                    if (tenantDepth == stringSchemaDepth) {
                        stringSchema = null;
                        stringSchemaDepth = -1;
                    } else if (tenantDepth == definitionDepth) {
                        definition = null;
                        definitionDepth = -1;
                    } else if (tenantDepth == memberDepth) {
                        parameterDefinition = null;
                        memberDepth = -1;
                    } else if (tenantDepth == definitionsDepth) {
                        definitionsDepth = -1;
                    } else if (tenantDepth == 1
                            && "TenantConfig".equals(reader.getLocalName())) {
                        return tenantConfig;
                    }
                    tenantDepth--;
                }
            }
        } catch (XMLStreamException e) {
            LOG.debugv("Ignoring malformed TenantConfig during parse: {0}", e.getMessage());
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (XMLStreamException e) {
                    LOG.debugv("Ignoring TenantConfig reader close failure: {0}", e.getMessage());
                }
            }
        }
        return null;
    }

    private static AwsException invalidTenantConfig(String message) {
        return new AwsException("InvalidArgument", message, 400);
    }

    private Map<String, String> parseDistributionConfigTopLevelValues(
            String body) {
        Map<String, String> values = new LinkedHashMap<>();
        if (body == null || body.isEmpty()) {
            return values;
        }
        try {
            XMLStreamReader reader = XmlParser.newStreamReader(body);
            boolean inDistributionConfig = false;
            int nestedDepth = 0;
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    String local = reader.getLocalName();
                    if (!inDistributionConfig
                            && "DistributionConfig".equals(local)) {
                        inDistributionConfig = true;
                        continue;
                    }
                    if (!inDistributionConfig) {
                        continue;
                    }
                    nestedDepth++;
                    if (nestedDepth == 1
                            && isDistributionConfigScalar(local)) {
                        values.put(local, reader.getElementText());
                        nestedDepth--;
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT
                        && inDistributionConfig) {
                    if (nestedDepth == 0
                            && "DistributionConfig".equals(
                                    reader.getLocalName())) {
                        inDistributionConfig = false;
                    } else {
                        nestedDepth--;
                    }
                }
            }
            reader.close();
        } catch (Exception e) {
            LOG.debugv(
                    "Invalid DistributionConfig XML: {0}",
                    e.getMessage());
            throw new AwsException(
                    "InvalidArgument",
                    "The DistributionConfig XML is invalid.",
                    400);
        }
        return values;
    }

    private static boolean isDistributionConfigScalar(String local) {
        return switch (local) {
            case "CallerReference",
                    "Enabled",
                    "Comment",
                    "DefaultRootObject",
                    "HttpVersion",
                    "PriceClass",
                    "IsIPV6Enabled",
                    "WebACLId",
                    "WebAclId",
                    "ContinuousDeploymentPolicyId",
                    "Staging",
                    "ConnectionMode" -> true;
            default -> false;
        };
    }

    /**
     * Parses the {@code CustomErrorResponses} block into a list of maps keyed by
     * {@code ErrorCode}, {@code ResponsePagePath}, {@code ResponseCode} and {@code ErrorCachingMinTTL}
     * (values kept as strings). CloudFront uses these to override an origin error with a custom
     * page/status — most notably the SPA fallback that turns a 403/404 into 200 {@code /index.html}.
     * An {@code ErrorCode} or {@code ErrorCachingMinTTL} that is not a number is refused, because an
     * SDK cannot read a response that carries one back. A negative {@code ErrorCachingMinTTL} is refused as AWS does.
     */
    private List<Map<String, Object>> parseCustomErrorResponses(String body) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (body == null || body.isEmpty()) {
            return result;
        }
        try {
            XMLStreamReader r = XmlParser.newStreamReader(body);
            boolean inBlock = false;
            boolean inItem = false;
            Map<String, Object> current = null;
            while (r.hasNext()) {
                int event = r.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    String local = r.getLocalName();
                    switch (local) {
                        case "CustomErrorResponses" -> inBlock = true;
                        case "CustomErrorResponse" -> {
                            if (inBlock) {
                                inItem = true;
                                current = new LinkedHashMap<>();
                            }
                        }
                        case "ErrorCode" -> {
                            if (inItem && current != null) {
                                current.put(local, String.valueOf(
                                        parseNonNegativeTimeout(local, r.getElementText().strip())));
                            }
                        }
                        case "ErrorCachingMinTTL" -> {
                            if (inItem && current != null) {
                                String ttl = r.getElementText().strip();
                                if (!ttl.isEmpty()) {
                                    current.put(local, String.valueOf(parseErrorCachingMinTtl(ttl)));
                                }
                            }
                        }
                        case "ResponsePagePath", "ResponseCode" -> {
                            if (inItem && current != null) {
                                current.put(local, r.getElementText());
                            }
                        }
                        default -> {
                        }
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    switch (r.getLocalName()) {
                        case "CustomErrorResponse" -> {
                            if (inItem && current != null) {
                                result.add(current);
                            }
                            inItem = false;
                            current = null;
                        }
                        case "CustomErrorResponses" -> inBlock = false;
                        default -> {
                        }
                    }
                }
            }
            r.close();
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            // A malformed CustomErrorResponses block yields the entries parsed so far rather than
            // failing the whole distribution create/update; log it so the cause is diagnosable.
            LOG.debugv("Ignoring malformed CustomErrorResponses during parse: {0}", e.getMessage());
        }
        return result;
    }

    /**
     * Parses the optional {@code Logging} block into {@code Enabled}, {@code IncludeCookies},
     * {@code Bucket} and {@code Prefix} (values kept as strings). A request that omits the block
     * yields an empty map rather than {@code null}, which {@link #xmlLogging} renders as the
     * disabled defaults CloudFront reports for a distribution that never asked for access logs.
     */
    private Map<String, Object> parseLogging(String body) {
        List<Map<String, String>> groups = XmlParser.extractGroups(body, "Logging");
        if (groups.isEmpty()) {
            return Map.of();
        }
        return new LinkedHashMap<>(groups.getFirst());
    }

    private Map<String, Object> parseGeoRestriction(String body) {
        List<Map<String, String>> groups = XmlParser.extractGroups(body, GEO_RESTRICTION);
        if (groups.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> geoRestriction = new LinkedHashMap<>(groups.getFirst());
        List<String> locations = XmlParser.extractAll(body, LOCATION);
        if (!locations.isEmpty()) {
            geoRestriction.put(LOCATIONS, locations);
        }
        return geoRestriction;
    }

    private List<Origin> parseOrigins(String body) {
        List<Origin> result = new ArrayList<>();
        if (body == null || body.isEmpty()) {
            return result;
        }
        try {
            XMLStreamReader r = XmlParser.newStreamReader(body);
            boolean inOrigins = false;
            boolean inOrigin = false;
            boolean inS3OriginConfig = false;
            boolean inCustomOriginConfig = false;
            boolean inOriginSslProtocols = false;
            Origin current = null;
            Map<String, String> s3Config = null;
            Map<String, Object> customConfig = null;
            List<String> sslProtocols = null;
            Integer sslProtocolsQuantity = null;
            Integer originReadTimeoutSeconds = null;
            boolean inCustomHeaders = false;
            boolean inCustomHeaderItems = false;
            boolean customHeaderItemsSeen = false;
            List<Map<String, String>> customHeaders = null;
            Map<String, String> currentHeader = null;
            Integer customHeadersQuantity = null;

            while (r.hasNext()) {
                int event = r.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    String local = r.getLocalName();
                    if (inCustomHeaders) {
                        boolean validElement = switch (local) {
                            case "Quantity" -> !inCustomHeaderItems
                                    && currentHeader == null
                                    && customHeadersQuantity == null;
                            case "Items" -> !inCustomHeaderItems
                                    && currentHeader == null
                                    && !customHeaderItemsSeen;
                            case "OriginCustomHeader" ->
                                    inCustomHeaderItems && currentHeader == null;
                            case "HeaderName" -> currentHeader != null
                                    && !currentHeader.containsKey("HeaderName");
                            case "HeaderValue" -> currentHeader != null
                                    && !currentHeader.containsKey("HeaderValue");
                            default -> false;
                        };
                        if (!validElement) {
                            throw invalidOriginCustomHeadersStructure();
                        }
                    }
                    switch (local) {
                        case "Origins" -> inOrigins = true;
                        case "Origin" -> {
                            if (inOrigins) {
                                inOrigin = true;
                                current = new Origin();
                            }
                        }
                        case "S3OriginConfig" -> {
                            if (inOrigin) {
                                inS3OriginConfig = true;
                                s3Config = new LinkedHashMap<>();
                            }
                        }
                        case "CustomOriginConfig" -> {
                            if (inOrigin) {
                                inCustomOriginConfig = true;
                                customConfig = new LinkedHashMap<>();
                            }
                        }
                        case "OriginSslProtocols" -> {
                            if (inCustomOriginConfig) {
                                inOriginSslProtocols = true;
                                sslProtocols = new ArrayList<>();
                            }
                        }
                        case "SslProtocol" -> {
                            if (inOriginSslProtocols && sslProtocols != null) {
                                sslProtocols.add(r.getElementText());
                            }
                        }
                        case "Id" -> {
                            if (inOrigin && !inS3OriginConfig && !inCustomOriginConfig && current != null) {
                                current.setId(r.getElementText());
                            }
                        }
                        case "DomainName" -> {
                            if (inOrigin && !inS3OriginConfig && !inCustomOriginConfig && current != null) {
                                current.setDomainName(r.getElementText());
                            }
                        }
                        case "OriginPath" -> {
                            if (inOrigin && !inS3OriginConfig && !inCustomOriginConfig && current != null) {
                                current.setOriginPath(r.getElementText());
                            }
                        }
                        case "OriginAccessControlId" -> {
                            if (inOrigin && !inS3OriginConfig && !inCustomOriginConfig && current != null) {
                                current.setOriginAccessControlId(r.getElementText());
                            }
                        }
                        case "ConnectionAttempts" -> {
                            if (inOrigin && !inS3OriginConfig && !inCustomOriginConfig && current != null) {
                                current.setConnectionAttempts(parseNonNegativeTimeout(
                                        "ConnectionAttempts", r.getElementText()));
                            }
                        }
                        case "ConnectionTimeout" -> {
                            if (inOrigin && !inS3OriginConfig && !inCustomOriginConfig && current != null) {
                                current.setConnectionTimeout(parseNonNegativeTimeout(
                                        "ConnectionTimeout", r.getElementText()));
                            }
                        }
                        case "ResponseCompletionTimeout" -> {
                            if (inOrigin && !inS3OriginConfig && !inCustomOriginConfig && current != null) {
                                current.setResponseCompletionTimeout(
                                        parseNonNegativeTimeout("ResponseCompletionTimeout", r.getElementText()));
                            }
                        }
                        case "OriginAccessIdentity" -> {
                            if (inS3OriginConfig && s3Config != null) {
                                s3Config.put("OriginAccessIdentity", r.getElementText());
                            }
                        }
                        case "HTTPPort" -> {
                            if (inCustomOriginConfig && customConfig != null) {
                                customConfig.put("HTTPPort", r.getElementText());
                            }
                        }
                        case "HTTPSPort" -> {
                            if (inCustomOriginConfig && customConfig != null) {
                                customConfig.put("HTTPSPort", r.getElementText());
                            }
                        }
                        case "OriginProtocolPolicy" -> {
                            if (inCustomOriginConfig && customConfig != null) {
                                customConfig.put("OriginProtocolPolicy", r.getElementText());
                            }
                        }
                        case "OriginKeepaliveTimeout" -> {
                            if (inCustomOriginConfig && customConfig != null) {
                                customConfig.put("OriginKeepaliveTimeout", parseNonNegativeTimeout(
                                        "InvalidOriginKeepaliveTimeout", "OriginKeepaliveTimeout",
                                        r.getElementText()));
                            }
                        }
                        case "OriginReadTimeout" -> {
                            if (inCustomOriginConfig && customConfig != null) {
                                originReadTimeoutSeconds = parseNonNegativeTimeout(
                                        "InvalidOriginReadTimeout", "OriginReadTimeout",
                                        r.getElementText());
                                customConfig.put("OriginReadTimeout", originReadTimeoutSeconds);
                            }
                        }
                        case "CustomHeaders" -> {
                            if (inOrigin) {
                                inCustomHeaders = true;
                                inCustomHeaderItems = false;
                                customHeaderItemsSeen = false;
                                customHeaders = new ArrayList<>();
                                customHeadersQuantity = null;
                            }
                        }
                        case "Quantity" -> {
                            if (inCustomHeaders && currentHeader == null) {
                                try {
                                    customHeadersQuantity = Integer.parseInt(r.getElementText());
                                } catch (NumberFormatException e) {
                                    throw inconsistentQuantities();
                                }
                            } else if (inOriginSslProtocols) {
                                try {
                                    sslProtocolsQuantity = Integer.parseInt(r.getElementText());
                                } catch (NumberFormatException e) {
                                    throw inconsistentQuantities();
                                }
                            }
                        }
                        case "Items" -> {
                            if (inCustomHeaders) {
                                inCustomHeaderItems = true;
                                customHeaderItemsSeen = true;
                            }
                        }
                        case "OriginCustomHeader" -> {
                            if (inCustomHeaders) {
                                currentHeader = new LinkedHashMap<>();
                            }
                        }
                        case "HeaderName" -> {
                            if (inCustomHeaders && currentHeader != null) {
                                currentHeader.put("HeaderName", r.getElementText());
                            }
                        }
                        case "HeaderValue" -> {
                            if (inCustomHeaders && currentHeader != null) {
                                currentHeader.put("HeaderValue", r.getElementText());
                            }
                        }
                        default -> {
                        }
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    switch (r.getLocalName()) {
                        case "S3OriginConfig" -> {
                            if (inS3OriginConfig && current != null) {
                                current.setS3OriginConfig(s3Config);
                            }
                            inS3OriginConfig = false;
                            s3Config = null;
                        }
                        case "OriginSslProtocols" -> {
                            if (inCustomOriginConfig && customConfig != null && sslProtocols != null) {
                                if (sslProtocolsQuantity == null || sslProtocolsQuantity != sslProtocols.size()) {
                                    throw inconsistentQuantities();
                                }
                                customConfig.put("OriginSslProtocols", sslProtocols);
                            }
                            inOriginSslProtocols = false;
                            sslProtocols = null;
                            sslProtocolsQuantity = null;
                        }
                        case "CustomOriginConfig" -> {
                            if (inCustomOriginConfig && current != null) {
                                current.setCustomOriginConfig(customConfig);
                            }
                            inCustomOriginConfig = false;
                            customConfig = null;
                        }
                        case "OriginCustomHeader" -> {
                            if (inCustomHeaders && currentHeader != null && customHeaders != null) {
                                customHeaders.add(currentHeader);
                            }
                            currentHeader = null;
                        }
                        case "Items" -> {
                            if (inCustomHeaders) {
                                if (currentHeader != null) {
                                    throw invalidOriginCustomHeadersStructure();
                                }
                                inCustomHeaderItems = false;
                            }
                        }
                        case "CustomHeaders" -> {
                            if (inCustomHeaders && current != null) {
                                int itemCount = customHeaders == null ? 0 : customHeaders.size();
                                if (customHeadersQuantity == null || customHeadersQuantity != itemCount) {
                                    throw inconsistentQuantities();
                                }
                                if (itemCount > 0 && !customHeaderItemsSeen) {
                                    throw invalidOriginCustomHeadersStructure();
                                }
                                current.setCustomHeaders(customHeaders);
                            }
                            inCustomHeaders = false;
                            inCustomHeaderItems = false;
                            customHeaderItemsSeen = false;
                            customHeaders = null;
                            customHeadersQuantity = null;
                        }
                        case "Origin" -> {
                            if (inOrigin && current != null) {
                                result.add(current);
                            }
                            inOrigin = false;
                            current = null;
                            originReadTimeoutSeconds = null;
                        }
                        case "Origins" -> inOrigins = false;
                        default -> {
                        }
                    }
                }
            }
            r.close();
            return result;
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            LOG.debugv("Rejecting malformed Origins during parse: {0}", e.getMessage());
            throw new AwsException(
                    "InvalidArgument",
                    "The origin configuration is invalid.",
                    400);
        }
    }

    private static AwsException inconsistentQuantities() {
        return new AwsException(
                "InconsistentQuantities",
                "The value of Quantity and the size of Items do not match.",
                400);
    }

    private static AwsException invalidOriginCustomHeadersStructure() {
        return new AwsException(
                "InvalidArgument",
                "The origin custom headers structure is invalid.",
                400);
    }

    private static int parseNonNegativeTimeout(String field, String rawValue) {
        return parseNonNegativeTimeout("InvalidArgument", field, rawValue);
    }

    private static int parseNonNegativeTimeout(String errorCode, String field, String rawValue) {
        try {
            int value = Integer.parseInt(rawValue);
            if (value < 0) {
                throw new NumberFormatException(rawValue);
            }
            return value;
        } catch (NumberFormatException e) {
            throw notANonNegativeInteger(errorCode, field);
        }
    }

    /** {@code ErrorCachingMinTTL} is a long in the API, unlike the members {@link #parseNonNegativeTimeout} reads. */
    private static long parseErrorCachingMinTtl(String rawValue) {
        try {
            long ttl = Long.parseLong(rawValue);
            CloudFrontService.refuseNegativeErrorCachingMinTtl(ttl);
            return ttl;
        } catch (NumberFormatException e) {
            throw notANonNegativeInteger("InvalidArgument", "ErrorCachingMinTTL");
        }
    }

    private static AwsException notANonNegativeInteger(String errorCode, String field) {
        return new AwsException(
                errorCode,
                "The parameter " + field + " must be a non-negative integer.",
                400);
    }

    private static int parseAssociationsQuantity(String value) {
        try {
            int quantity = Integer.parseInt(value.trim());
            if (quantity < 0) {
                throw new NumberFormatException("negative quantity");
            }
            return quantity;
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidArgument",
                    "The association Quantity must be a non-negative integer.", 400);
        }
    }

    private static void validateAssociationsQuantity(Integer declared, int itemCount) {
        if (declared != null && declared != itemCount) {
            throw inconsistentQuantities();
        }
    }

    private static long parseLongOrZero(String value) {
        if (value == null) {
            return 0L;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private DefaultCacheBehavior parseDefaultCacheBehavior(String body) {
        DefaultCacheBehavior dcb = new DefaultCacheBehavior();
        if (body == null || body.isEmpty()) {
            return dcb;
        }
        try {
            XMLStreamReader r = XmlParser.newStreamReader(body);
            while (r.hasNext()) {
                int event = r.next();
                if (event == XMLStreamConstants.START_ELEMENT
                        && "DefaultCacheBehavior".equals(r.getLocalName())) {
                    parseCacheBehaviorScope(r, "DefaultCacheBehavior", dcb);
                    break;
                }
            }
            r.close();
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            LOG.debugv("Invalid DefaultCacheBehavior XML: {0}", e.getMessage());
            throw new AwsException(
                    "InvalidArgument", "The DefaultCacheBehavior configuration is invalid.", 400);
        }
        return dcb;
    }

    private List<CacheBehavior> parseCacheBehaviors(String body) {
        List<CacheBehavior> result = new ArrayList<>();
        if (body == null || body.isEmpty()) {
            return result;
        }
        try {
            XMLStreamReader r = XmlParser.newStreamReader(body);
            boolean inCacheBehaviors = false;

            while (r.hasNext()) {
                int event = r.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    String local = r.getLocalName();
                    if ("CacheBehaviors".equals(local)) {
                        inCacheBehaviors = true;
                    } else if ("CacheBehavior".equals(local) && inCacheBehaviors) {
                        CacheBehavior current = new CacheBehavior();
                        parseCacheBehaviorScope(r, "CacheBehavior", current);
                        result.add(current);
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT
                        && "CacheBehaviors".equals(r.getLocalName())) {
                    inCacheBehaviors = false;
                }
            }
            r.close();
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            LOG.debugv("Invalid CacheBehaviors XML: {0}", e.getMessage());
            throw new AwsException(
                    "InvalidArgument", "The CacheBehaviors configuration is invalid.", 400);
        }
        return result;
    }

    /**
     * Parses one {@code DefaultCacheBehavior} or {@code CacheBehavior} element into
     * {@code target}. The reader must have just produced the {@code START_ELEMENT} for
     * {@code scopeElement}; this consumes everything up to and including its matching
     * {@code END_ELEMENT}.
     */
    private void parseCacheBehaviorScope(
            XMLStreamReader r, String scopeElement, CacheBehaviorSettings target)
            throws XMLStreamException {
        boolean inAllowedMethods = false;
        boolean inCachedMethods = false;
        boolean inTrustedKeyGroups = false;
        boolean sawTrustedKeyGroups = false;
        Boolean trustedKeyGroupsEnabled = null;
        Integer trustedKeyGroupsQuantity = null;
        List<String> allowedMethods = new ArrayList<>();
        List<String> cachedMethods = new ArrayList<>();
        List<String> trustedKeyGroups = new ArrayList<>();
        boolean inForwardedValues = false;
        boolean inForwardedCookies = false;
        boolean inForwardedCookieNames = false;
        boolean inForwardedHeaders = false;
        boolean inForwardedQueryStringCacheKeys = false;
        boolean sawForwardedValues = false;
        Boolean forwardedQueryString = null;
        String forwardedCookiesForward = null;
        List<String> forwardedCookieNames = new ArrayList<>();
        List<String> forwardedHeaders = new ArrayList<>();
        List<String> forwardedQueryStringCacheKeys = new ArrayList<>();
        boolean inLambdaAssociations = false;
        boolean inFunctionAssociations = false;
        Map<String, Object> currentLambdaAssociation = null;
        Map<String, String> currentFunctionAssociation = null;
        List<Map<String, Object>> lambdaAssociations = new ArrayList<>();
        List<Map<String, String>> functionAssociations = new ArrayList<>();
        Integer lambdaAssociationsQuantity = null;
        Integer functionAssociationsQuantity = null;

        while (r.hasNext()) {
            int event = r.next();
            if (event == XMLStreamConstants.START_ELEMENT) {
                String local = r.getLocalName();
                switch (local) {
                    case "LambdaFunctionAssociations" -> inLambdaAssociations = true;
                    case "FunctionAssociations" -> inFunctionAssociations = true;
                    case "LambdaFunctionAssociation" -> {
                        if (inLambdaAssociations) {
                            currentLambdaAssociation = new LinkedHashMap<>();
                        }
                    }
                    case "FunctionAssociation" -> {
                        if (inFunctionAssociations) {
                            currentFunctionAssociation = new LinkedHashMap<>();
                        }
                    }
                    case "LambdaFunctionARN" -> {
                        if (currentLambdaAssociation != null) {
                            currentLambdaAssociation.put("LambdaFunctionARN", r.getElementText());
                        }
                    }
                    case "FunctionARN" -> {
                        if (currentFunctionAssociation != null) {
                            currentFunctionAssociation.put("FunctionARN", r.getElementText());
                        }
                    }
                    case "IncludeBody" -> {
                        if (currentLambdaAssociation != null) {
                            currentLambdaAssociation.put(
                                    "IncludeBody", "true".equalsIgnoreCase(r.getElementText()));
                        }
                    }
                    case "EventType" -> {
                        if (currentLambdaAssociation != null) {
                            currentLambdaAssociation.put("EventType", r.getElementText());
                        } else if (currentFunctionAssociation != null) {
                            currentFunctionAssociation.put("EventType", r.getElementText());
                        }
                    }
                    case "TrustedKeyGroups" -> {
                        inTrustedKeyGroups = true;
                        sawTrustedKeyGroups = true;
                    }
                    case "Enabled" -> {
                        if (inTrustedKeyGroups) {
                            trustedKeyGroupsEnabled = parseTrustedKeyGroupsEnabled(r.getElementText());
                        }
                    }
                    case "Quantity" -> {
                        if (inTrustedKeyGroups) {
                            trustedKeyGroupsQuantity = parseTrustedKeyGroupsQuantity(r.getElementText());
                        } else if (inLambdaAssociations && currentLambdaAssociation == null) {
                            lambdaAssociationsQuantity = parseAssociationsQuantity(r.getElementText());
                        } else if (inFunctionAssociations && currentFunctionAssociation == null) {
                            functionAssociationsQuantity = parseAssociationsQuantity(r.getElementText());
                        }
                    }
                    case "KeyGroup" -> {
                        if (inTrustedKeyGroups) {
                            trustedKeyGroups.add(r.getElementText());
                        }
                    }
                    case "AllowedMethods" -> inAllowedMethods = true;
                    case "CachedMethods" -> {
                        if (inAllowedMethods) inCachedMethods = true;
                    }
                    case "ForwardedValues" -> {
                        inForwardedValues = true;
                        sawForwardedValues = true;
                    }
                    case "Cookies" -> {
                        if (inForwardedValues) inForwardedCookies = true;
                    }
                    case "WhitelistedNames" -> {
                        if (inForwardedCookies) inForwardedCookieNames = true;
                    }
                    case "Headers" -> {
                        if (inForwardedValues) inForwardedHeaders = true;
                    }
                    case "QueryStringCacheKeys" -> {
                        if (inForwardedValues) inForwardedQueryStringCacheKeys = true;
                    }
                    case "Name" -> {
                        if (inForwardedCookieNames) {
                            forwardedCookieNames.add(r.getElementText());
                        } else if (inForwardedHeaders) {
                            forwardedHeaders.add(r.getElementText());
                        } else if (inForwardedQueryStringCacheKeys) {
                            forwardedQueryStringCacheKeys.add(r.getElementText());
                        }
                    }
                    case "QueryString" -> {
                        if (inForwardedValues && !inForwardedCookies) {
                            forwardedQueryString = "true".equalsIgnoreCase(r.getElementText());
                        }
                    }
                    case "Forward" -> {
                        if (inForwardedCookies) forwardedCookiesForward = r.getElementText();
                    }
                    case "PathPattern" -> target.setPathPattern(r.getElementText());
                    case "TargetOriginId" -> target.setTargetOriginId(r.getElementText());
                    case "ViewerProtocolPolicy" -> target.setViewerProtocolPolicy(r.getElementText());
                    case "CachePolicyId" -> target.setCachePolicyId(r.getElementText());
                    case "OriginRequestPolicyId" -> target.setOriginRequestPolicyId(r.getElementText());
                    case "ResponseHeadersPolicyId" -> target.setResponseHeadersPolicyId(r.getElementText());
                    case "FieldLevelEncryptionId" -> target.setFieldLevelEncryptionId(r.getElementText());
                    case "RealtimeLogConfigArn" -> target.setRealtimeLogConfigArn(r.getElementText());
                    case "Compress" -> target.setCompress("true".equalsIgnoreCase(r.getElementText()));
                    case "SmoothStreaming" ->
                            target.setSmoothStreaming("true".equalsIgnoreCase(r.getElementText()));
                    case "MinTTL" -> target.setMinTTL(parseLongOrZero(r.getElementText()));
                    case "DefaultTTL" -> target.setDefaultTTL(parseLongOrZero(r.getElementText()));
                    case "MaxTTL" -> target.setMaxTTL(parseLongOrZero(r.getElementText()));
                    case "Method" -> {
                        if (inCachedMethods) {
                            cachedMethods.add(r.getElementText());
                        } else if (inAllowedMethods) {
                            allowedMethods.add(r.getElementText());
                        }
                    }
                    default -> {
                    }
                }
            } else if (event == XMLStreamConstants.END_ELEMENT) {
                String local = r.getLocalName();
                if (scopeElement.equals(local)) {
                    break;
                }
                switch (local) {
                    case "CachedMethods" -> inCachedMethods = false;
                    case "AllowedMethods" -> inAllowedMethods = false;
                    case "WhitelistedNames" -> inForwardedCookieNames = false;
                    case "Headers" -> inForwardedHeaders = false;
                    case "QueryStringCacheKeys" -> inForwardedQueryStringCacheKeys = false;
                    case "Cookies" -> inForwardedCookies = false;
                    case "ForwardedValues" -> inForwardedValues = false;
                    case "TrustedKeyGroups" -> inTrustedKeyGroups = false;
                    case "LambdaFunctionAssociations" -> inLambdaAssociations = false;
                    case "FunctionAssociations" -> inFunctionAssociations = false;
                    case "LambdaFunctionAssociation" -> {
                        if (currentLambdaAssociation != null) {
                            lambdaAssociations.add(currentLambdaAssociation);
                            currentLambdaAssociation = null;
                        }
                    }
                    case "FunctionAssociation" -> {
                        if (currentFunctionAssociation != null) {
                            functionAssociations.add(currentFunctionAssociation);
                            currentFunctionAssociation = null;
                        }
                    }
                    default -> {
                    }
                }
            }
        }

        if (!allowedMethods.isEmpty()) {
            target.setAllowedMethods(allowedMethods);
        }
        if (!cachedMethods.isEmpty()) {
            target.setCachedMethods(cachedMethods);
        }
        if (sawForwardedValues) {
            target.setForwardedValues(CacheBehaviorSettings.forwardedValues(
                    forwardedQueryString,
                    forwardedCookiesForward,
                    forwardedCookieNames,
                    forwardedHeaders,
                    forwardedQueryStringCacheKeys));
        }
        if (!trustedKeyGroups.isEmpty()) {
            target.setTrustedKeyGroups(trustedKeyGroups);
        }
        validateAssociationsQuantity(lambdaAssociationsQuantity, lambdaAssociations.size());
        validateAssociationsQuantity(functionAssociationsQuantity, functionAssociations.size());
        CloudFrontService.validateLambdaFunctionAssociations(lambdaAssociations);
        CloudFrontService.validateFunctionAssociations(functionAssociations);
        if (!lambdaAssociations.isEmpty()) {
            target.setLambdaFunctionAssociations(lambdaAssociations);
        }
        if (!functionAssociations.isEmpty()) {
            target.setFunctionAssociations(functionAssociations);
        }
        if (sawTrustedKeyGroups) {
            if (trustedKeyGroupsEnabled == null) {
                throw new AwsException(
                        "InvalidArgument", "TrustedKeyGroups must include Enabled.", 400);
            }
            validateTrustedKeyGroupsQuantity(trustedKeyGroupsQuantity, trustedKeyGroups.size());
            validateEnabledTrustedKeyGroups(trustedKeyGroupsEnabled, trustedKeyGroups.size());
            target.setTrustedKeyGroupsEnabled(trustedKeyGroupsEnabled);
        }
    }

    private static boolean parseTrustedKeyGroupsEnabled(String value) {
        if (!"true".equalsIgnoreCase(value)
                && !"false".equalsIgnoreCase(value)) {
            throw new AwsException(
                    "InvalidArgument",
                    "TrustedKeyGroups Enabled must be true or false.",
                    400);
        }
        return Boolean.parseBoolean(value);
    }

    private static int parseTrustedKeyGroupsQuantity(String value) {
        try {
            int quantity = Integer.parseInt(value);
            if (quantity < 0) {
                throw new NumberFormatException("negative quantity");
            }
            return quantity;
        } catch (NumberFormatException e) {
            throw new AwsException(
                    "InvalidArgument",
                    "TrustedKeyGroups Quantity must be a non-negative integer.",
                    400);
        }
    }

    private static void validateTrustedKeyGroupsQuantity(
            Integer quantity, int itemCount) {
        if (quantity == null) {
            throw new AwsException(
                    "InvalidArgument",
                    "TrustedKeyGroups must include Quantity.",
                    400);
        }
        if (quantity != itemCount) {
            throw CloudFrontErrors.inconsistentTrustedKeyGroupQuantity(quantity, itemCount);
        }
    }

    private static void validateEnabledTrustedKeyGroups(
            boolean enabled, int itemCount) {
        if (enabled && itemCount == 0) {
            throw CloudFrontErrors.trustedKeyGroupsEnabledWithoutItems();
        }
    }

    private List<String> parseAliases(String body) {
        List<String> result = new ArrayList<>();
        if (body == null || body.isEmpty()) {
            return result;
        }
        try {
            XMLStreamReader r = XmlParser.newStreamReader(body);
            boolean inAliases = false;
            while (r.hasNext()) {
                int event = r.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    String local = r.getLocalName();
                    if ("Aliases".equals(local)) {
                        inAliases = true;
                    } else if (inAliases && "CNAME".equals(local)) {
                        result.add(r.getElementText());
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    if ("Aliases".equals(r.getLocalName())) {
                        inAliases = false;
                    }
                }
            }
            r.close();
        } catch (Exception ignored) {
        }
        return result;
    }

    private Map<String, String> parseViewerCertificate(String body) {
        Map<String, String> result = new LinkedHashMap<>();
        if (body == null || body.isEmpty()) {
            return result;
        }
        try {
            XMLStreamReader r = XmlParser.newStreamReader(body);
            boolean inVc = false;
            while (r.hasNext()) {
                int event = r.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    String local = r.getLocalName();
                    if ("ViewerCertificate".equals(local)) {
                        inVc = true;
                    } else if (inVc) {
                        String text = r.getElementText();
                        result.put(local, text);
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    if ("ViewerCertificate".equals(r.getLocalName())) {
                        inVc = false;
                    }
                }
            }
            r.close();
        } catch (Exception ignored) {
        }
        return result;
    }

    /**
     * The batch a CreateInvalidation or CreateInvalidationForDistributionTenant request carries, checked as AWS
     * answers it: a missing batch, CallerReference, Paths or Paths.Quantity is MalformedXML at once, and a Quantity
     * that is not the number of paths given is InconsistentQuantities when the batch is taken from the supplier.
     */
    public static Supplier<Invalidation> readInvalidation(String body) {
        XmlParser.XmlElement batch = XmlParser.extractElementTree(body, "InvalidationBatch");
        if (batch == null) {
            throw missingInvalidationMember("invalidationBatch");
        }
        String callerReference = directChildText(batch, "CallerReference");
        if (callerReference == null) {
            throw missingInvalidationMember("invalidationBatch.callerReference");
        }
        XmlParser.XmlElement paths = batch.child("Paths");
        if (paths == null) {
            throw missingInvalidationMember("invalidationBatch.paths");
        }
        String quantity = directChildText(paths, "Quantity");
        if (quantity == null) {
            throw missingInvalidationMember("invalidationBatch.paths.quantity");
        }
        XmlParser.XmlElement items = paths.child("Items");
        List<String> pathItems = items == null ? List.of() : items.children().stream()
                .filter(child -> "Path".equals(child.name()))
                .map(XmlParser.XmlElement::rawText)
                .toList();
        int declared = declaredPaths(quantity);
        return () -> {
            if (declared != pathItems.size()) {
                throw new AwsException("InconsistentQuantities", "The specified quantity of Paths (" + declared
                        + ") does not match the actual quantity supplied (" + pathItems.size() + ").", 400);
            }
            Invalidation inv = new Invalidation();
            inv.setCallerReference(callerReference);
            inv.setPaths(pathItems);
            return inv;
        };
    }

    private static int declaredPaths(String quantity) {
        try {
            return Integer.parseInt(quantity.trim());
        } catch (NumberFormatException e) {
            throw inconsistentQuantities();
        }
    }

    private static AwsException missingInvalidationMember(String member) {
        return new AwsException("MalformedXML", "1 validation error detected: Value null at '" + member
                + "' failed to satisfy constraint: Member must not be null", 400);
    }

    /**
     * Text of a direct child of the config root. Policy configs nest other {@code Name} elements
     * (cookie, header and query-string items) that a flat first-match lookup would pick up.
     */
    /** The one child of {@code parent} named {@code name}, or null for none; more than one is refused. */
    private static XmlParser.XmlElement onlyChild(XmlParser.XmlElement parent, String name) {
        List<XmlParser.XmlElement> named = parent.children().stream().filter(child -> name.equals(child.name())).toList();
        if (named.size() > 1) {
            throw new AwsException("InvalidArgument", "An argument is invalid: a " + parent.name() + " holds one "
                    + name + ", but the request submits " + named.size(), 400);
        }
        return named.isEmpty() ? null : named.getFirst();
    }

    private static String directChildText(XmlParser.XmlElement root, String name) {
        XmlParser.XmlElement child = root == null ? null : root.child(name);
        return child == null ? null : child.rawText();
    }

    private CachePolicy parseCachePolicy(String body) {
        CachePolicy policy = new CachePolicy();
        XmlParser.XmlElement root = XmlParser.parseDocumentElementTree(body);
        policy.setName(directChildText(root, "Name"));
        policy.setComment(directChildText(root, "Comment"));
        policy.setConfig(CloudFrontPolicyConfigCodec.parseCachePolicy(body));
        return policy;
    }

    private OriginRequestPolicy parseOriginRequestPolicy(String body) {
        OriginRequestPolicy policy = new OriginRequestPolicy();
        XmlParser.XmlElement root = XmlParser.parseDocumentElementTree(body);
        policy.setName(directChildText(root, "Name"));
        policy.setComment(directChildText(root, "Comment"));
        policy.setConfig(CloudFrontPolicyConfigCodec.parseOriginRequestPolicy(body));
        return policy;
    }

    private ResponseHeadersPolicy parseResponseHeadersPolicy(String body) {
        ResponseHeadersPolicy policy = new ResponseHeadersPolicy();
        XmlParser.XmlElement root = XmlParser.parseDocumentElementTree(body);
        policy.setName(directChildText(root, "Name"));
        policy.setComment(directChildText(root, "Comment"));
        policy.setConfig(ResponseHeadersPolicyConfigCodec.parse(body));
        return policy;
    }

    private OriginAccessControl parseOriginAccessControl(String body) {
        OriginAccessControl oac = new OriginAccessControl();
        oac.setName(XmlParser.extractFirst(body, "Name", null));
        oac.setDescription(XmlParser.extractFirst(body, "Description", null));
        oac.setSigningProtocol(XmlParser.extractFirst(body, "SigningProtocol", null));
        oac.setSigningBehavior(XmlParser.extractFirst(body, "SigningBehavior", null));
        oac.setOriginAccessControlOriginType(
                XmlParser.extractFirst(body, "OriginAccessControlOriginType", null));
        return oac;
    }

    private CloudFrontOriginAccessIdentity parseOai(String body) {
        CloudFrontOriginAccessIdentity oai = new CloudFrontOriginAccessIdentity();
        oai.setCallerReference(XmlParser.extractFirst(body, "CallerReference", null));
        oai.setComment(XmlParser.extractFirst(body, "Comment", null));
        return oai;
    }

    private static void validateRequestXml(String body, String root) {
        if (!root.equals(XmlParser.rootElementName(body))) {
            throw invalidRequestXml();
        }
    }

    /** Refuses a cut-off body, of which the parsers would keep what they read before the error; an empty one passes. */
    private static void requireWellFormed(String body) {
        if (XmlBodies.isMalformed(body)) {
            throw invalidRequestXml();
        }
    }

    private static AwsException invalidRequestXml() {
        return new AwsException("InvalidArgument", "The request XML is malformed or has an invalid root element.", 400);
    }

    private CloudFrontFunction parseFunction(String body) {
        CloudFrontFunction fn = new CloudFrontFunction();
        fn.setName(XmlParser.extractFirst(body, "Name", null));
        fn.setComment(XmlParser.extractFirst(body, "Comment", null));
        fn.setRuntime(XmlParser.extractFirst(body, "Runtime", "cloudfront-js-2.0"));
        fn.setFunctionCode(XmlParser.extractFirst(body, "FunctionCode", null));
        fn.setKeyValueStoreArns(new ArrayList<>(XmlParser.extractAll(body, "KeyValueStoreARN")));
        return fn;
    }

    // ── Phase 2 XML builders ──────────────────────────────────────────────────

    private String xmlContinuousDeploymentPolicyResponse(ContinuousDeploymentPolicy policy) {
        XmlBuilder xml = new XmlBuilder()
                .start("ContinuousDeploymentPolicy")
                .elem("Id", policy.getId())
                .elem("LastModifiedTime",
                        policy.getLastModifiedTime() != null ? policy.getLastModifiedTime().toString() : "")
                .start("ContinuousDeploymentPolicyConfig")
                .elem("Enabled", policy.isEnabled());
        List<String> dns = policy.getStagingDistributionDnsNames();
        int dnsCount = dns != null ? dns.size() : 0;
        xml.start("StagingDistributionDnsNames").elem("Quantity", dnsCount);
        if (dnsCount > 0) {
            xml.start("Items");
            for (String d : dns) {
                xml.elem("DnsName", d);
            }
            xml.end("Items");
        }
        xml.end("StagingDistributionDnsNames")
                .end("ContinuousDeploymentPolicyConfig")
                .end("ContinuousDeploymentPolicy");
        return xml.build();
    }

    private String xmlPublicKeyResponse(PublicKey key) {
        return new XmlBuilder()
                .start("PublicKey")
                .elem("Id", key.getId())
                .elem("CreatedTime", key.getCreatedTime() != null ? key.getCreatedTime().toString() : "")
                .start("PublicKeyConfig")
                .elem("CallerReference", key.getCallerReference() != null ? key.getCallerReference() : "")
                .elem("Name", key.getName() != null ? key.getName() : "")
                .elem("EncodedKey", key.getEncodedKey() != null ? key.getEncodedKey() : "")
                .elem("Comment", key.getComment() != null ? key.getComment() : "")
                .end("PublicKeyConfig")
                .end("PublicKey")
                .build();
    }

    private String xmlPublicKeySummary(PublicKey key) {
        return new XmlBuilder()
                .start("PublicKeySummary")
                .elem("Id", key.getId())
                .elem("Name", key.getName() != null ? key.getName() : "")
                .elem("CreatedTime", key.getCreatedTime() != null ? key.getCreatedTime().toString() : "")
                .elem("EncodedKey", key.getEncodedKey() != null ? key.getEncodedKey() : "")
                .elem("Comment", key.getComment() != null ? key.getComment() : "")
                .end("PublicKeySummary")
                .build();
    }

    private String xmlKeyGroupResponse(KeyGroup group) {
        List<String> items = group.getItems() != null ? group.getItems() : List.of();
        XmlBuilder xml = new XmlBuilder()
                .start("KeyGroup")
                .elem("Id", group.getId())
                .elem("LastModifiedTime",
                        group.getLastModifiedTime() != null ? group.getLastModifiedTime().toString() : "")
                .start("KeyGroupConfig")
                .elem("Name", group.getName() != null ? group.getName() : "")
                .elem("Comment", group.getComment() != null ? group.getComment() : "")
                .raw(xmlDirectItems("Items", "PublicKey", items))
                .end("KeyGroupConfig")
                .end("KeyGroup");
        return xml.build();
    }

    private String xmlRealtimeLogConfigBody(RealtimeLogConfig cfg) {
        List<String> fields = cfg.getFields() != null ? cfg.getFields() : List.of();
        XmlBuilder xml = new XmlBuilder()
                .start("RealtimeLogConfig")
                .elem("ARN", cfg.getArn() != null ? cfg.getArn() : "")
                .elem("Name", cfg.getName() != null ? cfg.getName() : "")
                .elem("SamplingRate", cfg.getSamplingRate())
                .start("Fields");
        // FieldList / EndPointList are plain lists in the model (no Quantity/Items wrapper).
        for (String f : fields) {
            xml.elem("Field", f);
        }
        xml.end("Fields");
        xml.start("EndPoints");
        if (cfg.getEndPoints() != null) {
            for (Map<String, Object> ep : cfg.getEndPoints()) {
                xml.start("member").elem("StreamType", String.valueOf(ep.get("StreamType")));
                if (ep.get("KinesisStreamConfig") instanceof Map<?, ?> k) {
                    xml.start("KinesisStreamConfig")
                            .elem("RoleARN", String.valueOf(k.get("RoleARN")))
                            .elem("StreamARN", String.valueOf(k.get("StreamARN")))
                            .end("KinesisStreamConfig");
                }
                xml.end("member");
            }
        }
        xml.end("EndPoints");
        xml.end("RealtimeLogConfig");
        return xml.build();
    }

    private String xmlStreamingDistributionResponse(StreamingDistribution sd) {
        return new XmlBuilder()
                .start("StreamingDistribution", NS)
                .elem("Id", sd.getId())
                .elem("ARN", sd.getArn() != null ? sd.getArn() : "")
                .elem("Status", sd.getStatus())
                .elem("DomainName", sd.getDomainName() != null ? sd.getDomainName() : "")
                .elem("LastModifiedTime",
                        sd.getLastModifiedTime() != null ? sd.getLastModifiedTime().toString() : "")
                .start("ActiveTrustedSigners")
                .elem("Enabled", false)
                .elem("Quantity", 0)
                .end("ActiveTrustedSigners")
                .raw(xmlStreamingDistributionConfigBody(sd))
                .end("StreamingDistribution")
                .build();
    }

    private String xmlStreamingDistributionConfigBody(StreamingDistribution sd) {
        List<String> aliases = sd.getAliases() != null ? sd.getAliases() : List.of();
        XmlBuilder xml = new XmlBuilder()
                .start("StreamingDistributionConfig")
                .elem("CallerReference", sd.getCallerReference() != null ? sd.getCallerReference() : "")
                .elem("Comment", sd.getComment() != null ? sd.getComment() : "")
                .elem("Enabled", sd.isEnabled())
                .elem("PriceClass", sd.getPriceClass() != null ? sd.getPriceClass() : "PriceClass_All")
                .start("S3Origin")
                .elem("DomainName", sd.getS3Bucket() != null ? sd.getS3Bucket() : "")
                .elem("OriginAccessIdentity",
                        sd.getS3OriginAccessIdentity() != null ? sd.getS3OriginAccessIdentity() : "")
                .end("S3Origin")
                .start("Aliases").elem("Quantity", aliases.size());
        if (!aliases.isEmpty()) {
            xml.start("Items");
            for (String a : aliases) {
                xml.elem("CNAME", a);
            }
            xml.end("Items");
        }
        xml.end("Aliases")
                .start("TrustedSigners").elem("Enabled", false).elem("Quantity", 0).end("TrustedSigners")
                .end("StreamingDistributionConfig");
        return xml.build();
    }

    private String xmlFieldLevelEncryptionConfigResponse(FieldLevelEncryptionConfig cfg) {
        return new XmlBuilder()
                .start("FieldLevelEncryption", NS)
                .elem("Id", cfg.getId())
                .elem("LastModifiedTime", cfg.getLastModifiedTime().toString())
                .raw(fleConfigXml(cfg))
                .end("FieldLevelEncryption")
                .build();
    }

    private String xmlFieldLevelEncryptionProfileResponse(FieldLevelEncryptionProfile profile) {
        return new XmlBuilder()
                .start("FieldLevelEncryptionProfile", NS)
                .elem("Id", profile.getId())
                .elem("LastModifiedTime", profile.getLastModifiedTime().toString())
                .raw(fleProfileConfigXml(profile))
                .end("FieldLevelEncryptionProfile")
                .build();
    }

    /** A list entry is the stored config's members, minus CallerReference, under Id and LastModifiedTime. */
    private void xmlFieldLevelEncryptionSummary(XmlBuilder xml, String element, String id,
                                                Instant lastModified, String configXml,
                                                String configElement) {
        xml.start(element).elem("Id", id).elem("LastModifiedTime", lastModified.toString());
        XmlParser.XmlElement config = XmlParser.extractElementTree(configXml, configElement);
        for (XmlParser.XmlElement child : config.children()) {
            if (!"CallerReference".equals(child.name())) {
                xml.raw(xmlTree(child));
            }
        }
        xml.end(element);
    }

    private static String xmlTree(XmlParser.XmlElement element) {
        return xmlTree(element, null);
    }

    /** Serializes the tree; a non-null {@code xmlns} goes on the root element only. */
    private static String xmlTree(XmlParser.XmlElement element, String xmlns) {
        XmlBuilder xml = new XmlBuilder();
        writeXmlTree(xml, element, xmlns);
        return xml.build();
    }

    private static void writeXmlTree(XmlBuilder xml, XmlParser.XmlElement element, String xmlns) {
        if (element.children().isEmpty() && xmlns == null) {
            xml.elem(element.name(), element.rawText());
            return;
        }
        xml.start(element.name(), xmlns);
        element.children().forEach(child -> writeXmlTree(xml, child, null));
        xml.end(element.name());
    }

    private String xmlMonitoringSubscriptionResponse(MonitoringSubscription sub) {
        return new XmlBuilder()
                .start("MonitoringSubscription", NS)
                .start("RealtimeMetricsSubscriptionConfig")
                .elem("RealtimeMetricsSubscriptionStatus",
                        sub.getRealtimeMetricsSubscriptionStatus() != null
                                ? sub.getRealtimeMetricsSubscriptionStatus() : "Disabled")
                .end("RealtimeMetricsSubscriptionConfig")
                .end("MonitoringSubscription")
                .build();
    }

    // ── Phase 2 request parsers ───────────────────────────────────────────────

    private ContinuousDeploymentPolicy parseContinuousDeploymentPolicy(String body) {
        ContinuousDeploymentPolicy policy = new ContinuousDeploymentPolicy();
        policy.setEnabled("true".equalsIgnoreCase(XmlParser.extractFirst(body, "Enabled", "false")));
        policy.setStagingDistributionDnsNames(XmlParser.extractAll(body, "DnsName"));
        return policy;
    }

    private PublicKey parsePublicKey(String body) {
        PublicKey key = new PublicKey();
        key.setCallerReference(XmlParser.extractFirst(body, "CallerReference", null));
        key.setName(XmlParser.extractFirst(body, "Name", null));
        key.setEncodedKey(XmlParser.extractFirst(body, "EncodedKey", null));
        key.setComment(XmlParser.extractFirst(body, "Comment", null));
        return key;
    }

    private KeyGroup parseKeyGroup(String body) {
        KeyGroup group = new KeyGroup();
        group.setName(XmlParser.extractFirst(body, "Name", null));
        group.setComment(XmlParser.extractFirst(body, "Comment", null));
        group.setItems(XmlParser.extractAll(body, "PublicKey"));
        return group;
    }

    private RealtimeLogConfig parseRealtimeLogConfig(String body) {
        RealtimeLogConfig cfg = new RealtimeLogConfig();
        String name = XmlParser.extractFirst(body, "Name", null);
        String arn = XmlParser.extractFirst(body, "ARN", null);
        // Name wins; otherwise the full ARN goes to the service, which matches it against the stored ARN.
        cfg.setName(name != null && !name.isEmpty() ? name : arn);
        String sr = XmlParser.extractFirst(body, "SamplingRate", "100");
        long rate;
        try {
            rate = Long.parseLong(sr.trim());
        } catch (NumberFormatException e) {
            rate = 0;
        }
        if (rate < 1 || rate > 100) {
            throw new AwsException("InvalidArgument",
                    "The parameter SamplingRate must be an integer greater than 0 and less than or equal to 100.", 400);
        }
        cfg.setSamplingRate(rate);
        cfg.setFields(XmlParser.extractAll(body, "Field"));
        List<Map<String, Object>> endPoints = new ArrayList<>();
        // Each endpoint is a <member> of the request's own EndPoints, as botocore's EndPointList serializes it, where IAM
        // checks the role it names; an element under another name, or an EndPoints elsewhere in the body, is none, as
        // AWS's deserializer reads none of it.
        XmlParser.XmlElement root = XmlParser.parseDocumentElementTree(body);
        List<XmlParser.XmlElement> members = root == null ? List.of() : root.children().stream()
                .filter(child -> "EndPoints".equals(child.name()))
                .flatMap(list -> list.children().stream())
                .filter(child -> "member".equals(child.name()))
                .toList();
        for (XmlParser.XmlElement member : members) {
            Map<String, Object> ep = new LinkedHashMap<>();
            String streamType = directChildText(member, "StreamType");
            ep.put("StreamType", streamType);
            // IAM reads the role of every KinesisStreamConfig's every RoleARN and reads none from a body where one holds
            // elements, so an endpoint holding more than one of either, or an ARN holding elements, is refused rather
            // than saved from one the check did not read.
            XmlParser.XmlElement k = onlyChild(member, "KinesisStreamConfig");
            if (!"Kinesis".equals(streamType)) {
                throw new AwsException("InvalidArgument", "An argument is invalid: the only valid EndPoint "
                        + "StreamType is Kinesis but the request submits " + streamType, 400);
            }
            if (k == null) {
                throw new AwsException("InvalidArgument", "An argument is invalid: an EndPoint of StreamType "
                        + "Kinesis names the Kinesis data stream to send to, but the request submits one with "
                        + "no KinesisStreamConfig", 400);
            }
            Map<String, Object> kin = new LinkedHashMap<>();
            for (String child : List.of("RoleARN", "StreamARN")) {
                XmlParser.XmlElement held = onlyChild(k, child);
                if (held != null && !held.children().isEmpty()) {
                    throw new AwsException("InvalidArgument", "An argument is invalid: a KinesisStreamConfig's "
                            + child + " holds elements rather than an ARN", 400);
                }
                String v = directChildText(k, child);
                if (v == null || v.isEmpty()) {
                    throw new AwsException("InvalidArgument", "An argument is invalid: a KinesisStreamConfig "
                            + "needs both RoleARN and StreamARN, but the request submits one with no " + child, 400);
                }
                kin.put(child, v);
            }
            ep.put("KinesisStreamConfig", kin);
            endPoints.add(ep);
        }
        cfg.setEndPoints(endPoints);
        return cfg;
    }

    private StreamingDistribution parseStreamingDistribution(String body) {
        StreamingDistribution sd = new StreamingDistribution();
        sd.setCallerReference(XmlParser.extractFirst(body, "CallerReference", null));
        sd.setEnabled("true".equalsIgnoreCase(XmlParser.extractFirst(body, "Enabled", "false")));
        sd.setComment(XmlParser.extractFirst(body, "Comment", ""));
        sd.setPriceClass(XmlParser.extractFirst(body, "PriceClass", "PriceClass_All"));
        sd.setS3Bucket(XmlParser.extractFirst(body, "DomainName", null));
        sd.setS3OriginAccessIdentity(XmlParser.extractFirst(body, "OriginAccessIdentity", ""));
        sd.setAliases(XmlParser.extractAll(body, "CNAME"));
        return sd;
    }

    private FieldLevelEncryptionConfig parseFieldLevelEncryptionConfig(String body) {
        FieldLevelEncryptionConfig cfg = new FieldLevelEncryptionConfig();
        cfg.setCallerReference(XmlParser.extractFirst(body, "CallerReference", null));
        cfg.setComment(XmlParser.extractFirst(body, "Comment", null));
        cfg.setConfigXml(storedConfigXml(body, "FieldLevelEncryptionConfig"));
        return cfg;
    }

    private FieldLevelEncryptionProfile parseFieldLevelEncryptionProfile(String body) {
        FieldLevelEncryptionProfile profile = new FieldLevelEncryptionProfile();
        profile.setName(XmlParser.extractFirst(body, "Name", null));
        profile.setCallerReference(XmlParser.extractFirst(body, "CallerReference", null));
        profile.setComment(XmlParser.extractFirst(body, "Comment", null));
        profile.setConfigXml(storedConfigXml(body, "FieldLevelEncryptionProfileConfig"));
        return profile;
    }

    /** Puts the CloudFront namespace on a stored config element served as a response root. */
    private static String withNamespace(String configXml, String element) {
        return xmlTree(XmlParser.extractElementTree(configXml, element), NS);
    }

    /** Records stored before the config was kept whole carry only these fields; rebuild what that build kept. */
    static String fleConfigXml(FieldLevelEncryptionConfig cfg) {
        if (cfg.getConfigXml() != null) {
            return cfg.getConfigXml();
        }
        return new XmlBuilder().start("FieldLevelEncryptionConfig")
                .elem("CallerReference", cfg.getCallerReference() != null ? cfg.getCallerReference() : "")
                .elem("Comment", cfg.getComment() != null ? cfg.getComment() : "")
                .end("FieldLevelEncryptionConfig").build();
    }

    static String fleProfileConfigXml(FieldLevelEncryptionProfile profile) {
        if (profile.getConfigXml() != null) {
            return profile.getConfigXml();
        }
        return new XmlBuilder().start("FieldLevelEncryptionProfileConfig")
                .elem("Name", profile.getName() != null ? profile.getName() : "")
                .elem("CallerReference", profile.getCallerReference() != null ? profile.getCallerReference() : "")
                .elem("Comment", profile.getComment() != null ? profile.getComment() : "")
                .start("EncryptionEntities").elem("Quantity", 0).end("EncryptionEntities")
                .end("FieldLevelEncryptionProfileConfig").build();
    }

    /** Keeps the whole config element, so nested Quantity/Items lists read back as they were sent. */
    private static String storedConfigXml(String body, String element) {
        XmlParser.XmlElement config = XmlParser.extractElementTree(body, element);
        return config == null ? "<" + element + "/>" : xmlTree(config);
    }

    private MonitoringSubscription parseMonitoringSubscription(String body) {
        MonitoringSubscription sub = new MonitoringSubscription();
        sub.setRealtimeMetricsSubscriptionStatus(
                XmlParser.extractFirst(body, "RealtimeMetricsSubscriptionStatus", "Enabled"));
        return sub;
    }

    private Map<String, String> parseTags(String body) {
        return XmlTags.parse(body, "Tag", "Key", "Value");
    }

    private String xmlConnectionGroup(ConnectionGroup group, String root) {
        XmlBuilder xml = new XmlBuilder().start(root, NS);
        if ("ConnectionGroupSummary".equals(root)) {
            xml.elem("ETag", group.getEtag());
        }
        xml.elem("Id", group.getId())
                .elem("Arn", group.getArn())
                .elem("Name", group.getName())
                .elem("AnycastIpListId", group.getAnycastIpListId())
                .elem("RoutingEndpoint", group.getRoutingEndpoint())
                .elem("Status", group.getStatus())
                .elem("Enabled", group.getEnabled())
                .elem("Ipv6Enabled", group.getIpv6Enabled())
                .elem("IsDefault", group.getIsDefault())
                .elem("CreatedTime", group.getCreatedTime() != null ? group.getCreatedTime().toString() : "")
                .elem("LastModifiedTime",
                        group.getLastModifiedTime() != null ? group.getLastModifiedTime().toString() : "");
        if (group.getViewerFallbackDistributionId() != null) {
            xml.start("ViewerFallback")
                    .elem("DistributionId", group.getViewerFallbackDistributionId())
                    .end("ViewerFallback");
        }
        if (group.getTags() != null && !group.getTags().isEmpty()) {
            xml.start("Tags").start("Items");
            for (Map.Entry<String, String> tag : group.getTags().entrySet()) {
                xml.start("Tag")
                        .elem("Key", tag.getKey())
                        .elem("Value", tag.getValue())
                        .end("Tag");
            }
            xml.end("Items").end("Tags");
        }
        return xml.end(root).build();
    }

    private static Boolean xmlBoolean(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return "true".equalsIgnoreCase(value.strip()) || "1".equals(value.strip());
    }

    private static Integer parseMaxItems(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(value.strip());
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidArgument", "The MaxItems specified is not valid.", 400);
        }
    }

    private static String viewerFallbackDistributionId(String body) {
        for (Map<String, String> fallback : XmlParser.extractGroups(body, "ViewerFallback")) {
            return blankToNull(fallback.get("DistributionId"));
        }
        return null;
    }

    private static String tenantText(XmlParser.XmlElement request, String name) {
        XmlParser.XmlElement child = request == null ? null : request.child(name);
        return child == null || child.text().isEmpty() ? null : child.text();
    }

    /** The {@code Domains} members, or null when the request carries no {@code Domains}. */
    private static List<String> tenantDomains(XmlParser.XmlElement request) {
        XmlParser.XmlElement domains = request == null ? null : request.child("Domains");
        if (domains == null) {
            return null;
        }
        List<String> result = new ArrayList<>();
        for (XmlParser.XmlElement item : domains.children()) {
            XmlParser.XmlElement domain = item.child("Domain");
            result.add(domain == null ? null : domain.text());
        }
        return result;
    }

    /** The {@code ManagedCertificateRequest}, or null when the request carries none. */
    private static ManagedCertificateRequest managedCertificateRequest(XmlParser.XmlElement request) {
        XmlParser.XmlElement element = request == null ? null : request.child("ManagedCertificateRequest");
        if (element == null) {
            return null;
        }
        return new ManagedCertificateRequest(tenantText(element, "ValidationTokenHost"),
                tenantText(element, "PrimaryDomainName"),
                tenantText(element, "CertificateTransparencyLoggingPreference"));
    }

    private static Map<String, String> tenantParameters(XmlParser.XmlElement request) {
        XmlParser.XmlElement parameters = request == null ? null : request.child("Parameters");
        if (parameters == null) {
            return null;
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (XmlParser.XmlElement parameter : parameters.children()) {
            result.put(tenantText(parameter, "Name"), tenantText(parameter, "Value"));
        }
        return result;
    }

    private static TenantCustomizations tenantCustomizations(XmlParser.XmlElement request) {
        XmlParser.XmlElement element = request == null ? null : request.child("Customizations");
        if (element == null) {
            return null;
        }
        TenantCustomizations customizations = new TenantCustomizations();
        XmlParser.XmlElement webAcl = element.child("WebAcl");
        if (webAcl != null) {
            customizations.setWebAclAction(tenantText(webAcl, "Action"));
            customizations.setWebAclArn(tenantText(webAcl, "Arn"));
        }
        XmlParser.XmlElement certificate = element.child("Certificate");
        if (certificate != null) {
            customizations.setCertificateArn(tenantText(certificate, "Arn"));
        }
        XmlParser.XmlElement geo = element.child("GeoRestrictions");
        if (geo != null) {
            customizations.setGeoRestrictionType(tenantText(geo, "RestrictionType"));
            XmlParser.XmlElement locations = geo.child("Locations");
            if (locations != null) {
                List<String> codes = new ArrayList<>();
                for (XmlParser.XmlElement location : locations.children()) {
                    codes.add(location.text());
                }
                customizations.setGeoLocations(codes);
            }
        }
        return customizations;
    }

    private String xmlDistributionTenant(DistributionTenant tenant) {
        XmlBuilder xml = new XmlBuilder().start("DistributionTenant", NS)
                .elem("Id", tenant.getId())
                .elem("DistributionId", tenant.getDistributionId())
                .elem("Name", tenant.getName())
                .elem("Arn", tenant.getArn());
        appendTenantDomains(xml, tenant);
        Map<String, String> tags = service.listTagsForResource(tenant.getArn());
        if (!tags.isEmpty()) {
            xml.start("Tags").start("Items");
            for (Map.Entry<String, String> tag : tags.entrySet()) {
                xml.start("Tag")
                        .elem("Key", tag.getKey())
                        .elem("Value", tag.getValue())
                        .end("Tag");
            }
            xml.end("Items").end("Tags");
        }
        appendTenantCustomizations(xml, tenant);
        if (tenant.getParameters() != null && !tenant.getParameters().isEmpty()) {
            xml.start("Parameters");
            for (Map.Entry<String, String> parameter : tenant.getParameters().entrySet()) {
                xml.start("member")
                        .elem("Name", parameter.getKey())
                        .elem("Value", parameter.getValue())
                        .end("member");
            }
            xml.end("Parameters");
        }
        xml.elem("ConnectionGroupId", tenant.getConnectionGroupId())
                .elem("CreatedTime", tenant.getCreatedTime().toString())
                .elem("LastModifiedTime", tenant.getLastModifiedTime().toString())
                .elem("Enabled", tenant.getEnabled())
                .elem("Status", tenant.getStatus());
        return xml.end("DistributionTenant").build();
    }

    private static String xmlDistributionTenantSummary(DistributionTenant tenant) {
        XmlBuilder xml = new XmlBuilder().start("DistributionTenantSummary", NS)
                .elem("Id", tenant.getId())
                .elem("DistributionId", tenant.getDistributionId())
                .elem("Name", tenant.getName())
                .elem("Arn", tenant.getArn());
        appendTenantDomains(xml, tenant);
        xml.elem("ConnectionGroupId", tenant.getConnectionGroupId());
        appendTenantCustomizations(xml, tenant);
        xml.elem("CreatedTime", tenant.getCreatedTime().toString())
                .elem("LastModifiedTime", tenant.getLastModifiedTime().toString())
                .elem("ETag", tenant.getEtag())
                .elem("Enabled", tenant.getEnabled())
                .elem("Status", tenant.getStatus());
        return xml.end("DistributionTenantSummary").build();
    }

    /**
     * A domain reads back {@code inactive} while the tenant's managed certificate is not issued, and
     * {@code active} otherwise. The
     * {@code Domains} and {@code Parameters} lists declare no member name, so the SDKs read their
     * items as {@code member} elements; requests are read by position, whatever the items are called.
     */
    private static void appendTenantDomains(XmlBuilder xml, DistributionTenant tenant) {
        xml.start("Domains");
        String status = tenant.awaitsManagedCertificate() ? "inactive" : "active";
        for (String domain : tenant.getDomains()) {
            xml.start("member")
                    .elem("Domain", domain)
                    .elem("Status", status)
                    .end("member");
        }
        xml.end("Domains");
    }

    private static void appendTenantCustomizations(XmlBuilder xml, DistributionTenant tenant) {
        TenantCustomizations customizations = tenant.getCustomizations();
        if (customizations == null || customizations.isEmpty()) {
            return;
        }
        xml.start("Customizations");
        if (customizations.getWebAclAction() != null) {
            xml.start("WebAcl").elem("Action", customizations.getWebAclAction());
            if (customizations.getWebAclArn() != null) {
                xml.elem("Arn", customizations.getWebAclArn());
            }
            xml.end("WebAcl");
        }
        if (customizations.getCertificateArn() != null) {
            xml.start("Certificate").elem("Arn", customizations.getCertificateArn()).end("Certificate");
        }
        if (customizations.getGeoRestrictionType() != null) {
            xml.start("GeoRestrictions").elem("RestrictionType", customizations.getGeoRestrictionType());
            if (customizations.getGeoLocations() != null && !customizations.getGeoLocations().isEmpty()) {
                xml.start("Locations");
                for (String location : customizations.getGeoLocations()) {
                    xml.elem("Location", location);
                }
                xml.end("Locations");
            }
            xml.end("GeoRestrictions");
        }
        xml.end("Customizations");
    }
}
