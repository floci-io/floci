package io.floci.aws.services.route53;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.XmlBodies;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.route53.Route53Service.CreateZoneResult;
import io.floci.aws.services.route53.model.AliasTarget;
import io.floci.aws.services.route53.model.ChangeInfo;
import io.floci.aws.services.route53.model.CidrCollection;
import io.floci.aws.services.route53.model.CidrRoutingConfig;
import io.floci.aws.services.route53.model.DelegationSet;
import io.floci.aws.services.route53.model.HealthCheck;
import io.floci.aws.services.route53.model.HealthCheckConfig;
import io.floci.aws.services.route53.model.HostedZone;
import io.floci.aws.services.route53.model.ResourceRecord;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import io.floci.aws.services.route53.model.VpcAssociation;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import tools.jackson.databind.JsonNode;

import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

@Path("/2013-04-01")
public class Route53Controller {

    private static final String NS = AwsNamespaces.ROUTE53;
    private static final String XML = "application/xml";

    private static final Set<String> CHANGE_ACTIONS = Set.of("CREATE", "DELETE", "UPSERT");
    /** Where a change batch's elements sit below the request's root, as Route 53's schema nests them. */
    private static final String CHANGES = "ChangeBatch/Changes";
    private static final String CHANGE = CHANGES + "/Change";
    private static final String RECORD_SET = CHANGE + "/ResourceRecordSet";
    private static final String RESOURCE_RECORD = RECORD_SET + "/ResourceRecords/ResourceRecord";
    private static final String ALIAS_TARGET = RECORD_SET + "/AliasTarget";
    private static final String CIDR_ROUTING = RECORD_SET + "/CidrRoutingConfig";
    private static final Set<String> RECORD_SET_TEXT = Set.of("Name", "Type", "TTL", "SetIdentifier",
            "MultiValueAnswer", "Weight", "Region", "Failover", "HealthCheckId");
    private static final Set<String> ALIAS_TARGET_TEXT = Set.of("HostedZoneId", "DNSName", "EvaluateTargetHealth");
    private static final Set<String> CIDR_ROUTING_TEXT = Set.of("CollectionId", "LocationName");
    /** Where ListTagsForResources names its resources, below the request's root. */
    private static final String RESOURCE_ID = "ResourceIds.ResourceId";

    @Inject
    Route53Service service;

    @POST
    @Path("/delegationset")
    public Response createReusableDelegationSet(String body) {
        try {
            if (!"CreateReusableDelegationSetRequest".equals(XmlParser.rootElementName(body))) {
                throw new AwsException("InvalidInput",
                        "The request body must be a CreateReusableDelegationSetRequest document.", 400);
            }
            DelegationSet set = service.createReusableDelegationSet(XmlParser.extractFirst(body, "CallerReference", null),
                    XmlParser.extractFirst(body, "HostedZoneId", null));
            String xml = new XmlBuilder().start("CreateReusableDelegationSetResponse", NS)
                    .raw(xmlDelegationSet(set)).end("CreateReusableDelegationSetResponse").build();
            return Response.created(URI.create("/2013-04-01/delegationset/" + set.id())).type(XML).entity(xml).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/delegationset/{Id}")
    public Response getReusableDelegationSet(@PathParam("Id") String id) {
        try {
            String xml = new XmlBuilder().start("GetReusableDelegationSetResponse", NS)
                    .raw(xmlDelegationSet(service.getReusableDelegationSet(id)))
                    .end("GetReusableDelegationSetResponse").build();
            return Response.ok(xml, XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @DELETE
    @Path("/delegationset/{Id}")
    public Response deleteReusableDelegationSet(@PathParam("Id") String id) {
        try {
            service.deleteReusableDelegationSet(id);
            return Response.ok().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/delegationset")
    public Response listReusableDelegationSets(@QueryParam("marker") String marker,
                                               @QueryParam("maxitems") @DefaultValue("100") String maxItems) {
        try {
            Route53Pagination.Page<DelegationSet> page = service.pageReusableDelegationSets(marker, maxItems);
            XmlBuilder xml = new XmlBuilder().start("ListReusableDelegationSetsResponse", NS).start("DelegationSets");
            for (DelegationSet set : page.items()) {
                xml.raw(xmlDelegationSet(set));
            }
            xml.end("DelegationSets").elem("Marker", marker == null ? "" : marker)
                    .elem("IsTruncated", page.isTruncated());
            if (page.isTruncated()) {
                xml.elem("NextMarker", page.nextMarker());
            }
            xml.elem("MaxItems", maxItems).end("ListReusableDelegationSetsResponse");
            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── Hosted Zones ──────────────────────────────────────────────────────────

    @POST
    @Path("/hostedzone")
    public Response createHostedZone(String body) {
        try {
            String name = XmlParser.extractFirst(body, "Name", null);
            String callerRef = XmlParser.extractFirst(body, "CallerReference", null);
            String comment = XmlParser.extractFirst(body, "Comment", null);
            VpcAssociation vpcAssociation = parseVpcAssociation(body);
            if (vpcAssociation != null) {
                requireModelledVpcRegion(vpcAssociation.getVpcRegion());
            }

            if (name == null || callerRef == null) {
                throw new AwsException("InvalidInput", "Name and CallerReference are required.", 400);
            }

            String delegationSetId = XmlParser.extractFirst(body, "DelegationSetId", null);
            if (delegationSetId != null && Boolean.parseBoolean(XmlParser.extractFirst(body, "PrivateZone", "false"))) {
                throw new AwsException("InvalidInput", "A private hosted zone cannot use a reusable delegation set.", 400);
            }
            CreateZoneResult result = service.createHostedZone(name, callerRef, comment, vpcAssociation, delegationSetId);
            XmlBuilder xml = new XmlBuilder()
                    .start("CreateHostedZoneResponse", NS)
                    .raw(xmlHostedZone(result.zone()))
                    .raw(xmlChangeInfo(result.change()))
                    .raw(xmlDelegationSet(service.getDelegationSet(result.zone())));
            if (!result.zone().getVpcAssociations().isEmpty()) {
                xml.raw(xmlVpcAssociation(result.zone().getVpcAssociations().getFirst()));
            }
            xml.end("CreateHostedZoneResponse");

            return Response.created(URI.create("/2013-04-01/hostedzone/" + result.zone().getId()))
                    .type(XML)
                    .entity(xml.build())
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/hostedzone/{Id}")
    public Response getHostedZone(@PathParam("Id") String id) {
        try {
            HostedZone zone = service.getHostedZone(id);
            String xml = new XmlBuilder()
                    .start("GetHostedZoneResponse", NS)
                    .raw(xmlHostedZone(zone))
                    .raw(xmlDelegationSet(service.getDelegationSet(zone)))
                    .raw(xmlVpcAssociations(zone.getVpcAssociations()))
                    .end("GetHostedZoneResponse")
                    .build();
            return Response.ok(xml, XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @POST
    @Path("/hostedzone/{Id}")
    public Response updateHostedZoneComment(@PathParam("Id") String id, String body) {
        try {
            if (body != null && !body.isBlank()
                    && !"UpdateHostedZoneCommentRequest".equals(XmlParser.rootElementName(body))) {
                throw new AwsException("InvalidInput",
                        "The request body must be an UpdateHostedZoneCommentRequest document.", 400);
            }
            String comment = XmlParser.extractFirst(body, "Comment", null);
            HostedZone zone = service.updateHostedZoneComment(id, comment);
            String xml = new XmlBuilder()
                    .start("UpdateHostedZoneCommentResponse", NS)
                    .raw(xmlHostedZone(zone))
                    .end("UpdateHostedZoneCommentResponse")
                    .build();
            return Response.ok(xml, XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @DELETE
    @Path("/hostedzone/{Id}")
    public Response deleteHostedZone(@PathParam("Id") String id) {
        try {
            ChangeInfo change = service.deleteHostedZone(id);
            String xml = new XmlBuilder()
                    .start("DeleteHostedZoneResponse", NS)
                    .raw(xmlChangeInfo(change))
                    .end("DeleteHostedZoneResponse")
                    .build();
            return Response.ok(xml, XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/hostedzone")
    public Response listHostedZones(@QueryParam("marker") String marker,
                                     @QueryParam("maxitems") @DefaultValue("100") int maxItems,
                                     @QueryParam("delegationsetid") String delegationSetId) {
        try {
            Route53Pagination.requirePositive(maxItems);
            Route53Pagination.Page<HostedZone> page = service.pageHostedZones(marker, maxItems, delegationSetId);

            XmlBuilder xml = new XmlBuilder()
                    .start("ListHostedZonesResponse", NS)
                    .start("HostedZones");
            for (HostedZone zone : page.items()) {
                xml.raw(xmlHostedZone(zone));
            }
            xml.end("HostedZones")
               .elem("Marker", marker != null ? marker : "")
               .elem("IsTruncated", String.valueOf(page.isTruncated()));
            if (page.isTruncated()) {
                xml.elem("NextMarker", page.nextMarker());
            }
            xml.elem("MaxItems", String.valueOf(maxItems))
               .end("ListHostedZonesResponse");

            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/hostedzonesbyname")
    public Response listHostedZonesByName(@QueryParam("dnsname") String dnsName,
                                           @QueryParam("hostedzoneid") String hostedZoneId,
                                           @QueryParam("maxitems") @DefaultValue("100") int maxItems) {
        try {
            Route53Pagination.requirePositive(maxItems);
            Route53Pagination.Page<HostedZone> page = service.pageHostedZonesByName(dnsName, hostedZoneId, maxItems);

            XmlBuilder xml = new XmlBuilder()
                    .start("ListHostedZonesByNameResponse", NS)
                    .start("HostedZones");
            for (HostedZone zone : page.items()) {
                xml.raw(xmlHostedZone(zone));
            }
            xml.end("HostedZones")
               .elem("IsTruncated", String.valueOf(page.isTruncated()))
               .elem("MaxItems", String.valueOf(maxItems));
            if (dnsName != null && !dnsName.isEmpty()) {
                xml.elem("DNSName", dnsName);
            }
            if (hostedZoneId != null && !hostedZoneId.isEmpty()) {
                xml.elem("HostedZoneId", hostedZoneId);
            }
            if (page.isTruncated()) {
                xml.elem("NextDNSName", page.nextItem().getName())
                   .elem("NextHostedZoneId", page.nextMarker());
            }
            xml.end("ListHostedZonesByNameResponse");

            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── VPC Associations ──────────────────────────────────────────────────────

    @POST
    @Path("/hostedzone/{Id}/associatevpc")
    public Response associateVpcWithHostedZone(@PathParam("Id") String id, String body) {
        try {
            VpcAssociation vpc = requireVpcAssociation(body);
            String comment = XmlParser.extractFirst(body, "Comment", null);
            ChangeInfo change = service.associateVpcWithHostedZone(id, vpc, comment);
            String xml = new XmlBuilder()
                    .start("AssociateVPCWithHostedZoneResponse", NS)
                    .raw(xmlChangeInfo(change))
                    .end("AssociateVPCWithHostedZoneResponse")
                    .build();
            return Response.ok(xml, XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @POST
    @Path("/hostedzone/{Id}/disassociatevpc")
    public Response disassociateVpcFromHostedZone(@PathParam("Id") String id, String body) {
        try {
            VpcAssociation vpc = requireVpcAssociationWithoutRegionCheck(body);
            String comment = XmlParser.extractFirst(body, "Comment", null);
            ChangeInfo change = service.disassociateVpcFromHostedZone(id, vpc, comment);
            String xml = new XmlBuilder()
                    .start("DisassociateVPCFromHostedZoneResponse", NS)
                    .raw(xmlChangeInfo(change))
                    .end("DisassociateVPCFromHostedZoneResponse")
                    .build();
            return Response.ok(xml, XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    /** Creates the authorization required before a different account associates its VPC. */
    @POST
    @Path("/hostedzone/{Id}/authorizevpcassociation")
    public Response createVpcAssociationAuthorization(@PathParam("Id") String id, String body) {
        try {
            VpcAssociation vpc = requireVpcAssociation(body);
            service.createVpcAssociationAuthorization(id, vpc);
            String xml = new XmlBuilder()
                    .start("CreateVPCAssociationAuthorizationResponse", NS)
                    .elem("HostedZoneId", id)
                    .raw(xmlVpcAssociation(vpc))
                    .end("CreateVPCAssociationAuthorizationResponse")
                    .build();
            return Response.ok(xml, XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    /** Counterpart to {@link #createVpcAssociationAuthorization}; AWS returns an empty body. */
    @POST
    @Path("/hostedzone/{Id}/deauthorizevpcassociation")
    public Response deleteVpcAssociationAuthorization(@PathParam("Id") String id, String body) {
        try {
            VpcAssociation vpc = requireVpcAssociation(body);
            service.deleteVpcAssociationAuthorization(id, vpc);
            return Response.ok().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/hostedzone/{Id}/authorizevpcassociation")
    public Response listVpcAssociationAuthorizations(@PathParam("Id") String id,
                                                     @QueryParam("maxresults") @DefaultValue("50") int maxResults,
                                                     @QueryParam("nexttoken") String nextToken) {
        try {
            if (maxResults <= 0) {
                throw new AwsException("InvalidInput", "MaxResults must be a positive integer.", 400);
            }
            List<VpcAssociation> authorizations = service.listVpcAssociationAuthorizations(id);
            int start = 0;
            if (nextToken != null && !nextToken.isEmpty()) {
                start = -1;
                for (int i = 0; i < authorizations.size(); i++) {
                    if (authorizationToken(authorizations.get(i)).equals(nextToken)) {
                        start = i + 1;
                        break;
                    }
                }
                if (start < 0) {
                    throw new AwsException("InvalidPaginationToken",
                            "Invalid value for NextToken: " + nextToken, 400);
                }
            }
            int end = Math.min(authorizations.size(), start + maxResults);
            List<VpcAssociation> page = authorizations.subList(start, end);

            XmlBuilder xml = new XmlBuilder()
                    .start("ListVPCAssociationAuthorizationsResponse", NS)
                    .elem("HostedZoneId", id)
                    .start("VPCs");
            for (VpcAssociation vpc : page) {
                xml.raw(xmlVpcAssociation(vpc));
            }
            xml.end("VPCs");
            if (end < authorizations.size() && !page.isEmpty()) {
                xml.elem("NextToken", authorizationToken(page.get(page.size() - 1)));
            }
            xml.end("ListVPCAssociationAuthorizationsResponse");
            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/hostedzonesbyvpc")
    public Response listHostedZonesByVpc(@QueryParam("vpcid") String vpcId,
                                         @QueryParam("vpcregion") String vpcRegion,
                                         @QueryParam("maxitems") @DefaultValue("100") int maxItems,
                                         @QueryParam("nexttoken") String nextToken,
                                         @Context UriInfo uriInfo) {
        try {
            // One VPC, as IAM reads route53:VPCs from these same parameters: a second copy of either is refused.
            for (String parameter : List.of("vpcid", "vpcregion")) {
                if (uriInfo != null && uriInfo.getQueryParameters().getOrDefault(parameter, List.of()).size() > 1) {
                    throw new AwsException("InvalidInput", "The request names " + parameter + " more than once.", 400);
                }
            }
            if (vpcId == null || vpcId.isEmpty()) {
                throw new AwsException("InvalidInput", "VPCId is required.", 400);
            }
            if (vpcRegion == null || vpcRegion.isEmpty()) {
                throw new AwsException("InvalidInput", "VPCRegion is required.", 400);
            }
            // Deliberately not enum-gated: an association persisted under a region since
            // retired from VPC_REGIONS (or from before this check existed) must remain listable.

            Route53Pagination.requirePositive(maxItems);

            List<HostedZone> zones = service.listHostedZonesByVpc(vpcId, vpcRegion);
            if (nextToken != null && !nextToken.isEmpty()) {
                int idx = -1;
                for (int i = 0; i < zones.size(); i++) {
                    if (zones.get(i).getId().equals(nextToken)) {
                        idx = i + 1;
                        break;
                    }
                }
                if (idx < 0) {
                    throw new AwsException("InvalidPaginationToken",
                            "Invalid value for NextToken: " + nextToken, 400);
                }
                zones = zones.subList(idx, zones.size());
            }
            boolean truncated = zones.size() > maxItems;
            if (truncated) {
                zones = zones.subList(0, maxItems);
            }

            XmlBuilder xml = new XmlBuilder()
                    .start("ListHostedZonesByVPCResponse", NS)
                    .start("HostedZoneSummaries");
            for (HostedZone zone : zones) {
                xml.raw(xmlHostedZoneSummary(zone));
            }
            xml.end("HostedZoneSummaries")
               .elem("MaxItems", String.valueOf(maxItems));
            if (truncated) {
                xml.elem("NextToken", zones.get(zones.size() - 1).getId());
            }
            xml.end("ListHostedZonesByVPCResponse");

            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/hostedzonecount")
    public Response getHostedZoneCount() {
        String xml = new XmlBuilder()
                .start("GetHostedZoneCountResponse", NS)
                .elem("HostedZoneCount", service.getHostedZoneCount())
                .end("GetHostedZoneCountResponse")
                .build();
        return Response.ok(xml, XML).build();
    }

    // ── Resource Record Sets ──────────────────────────────────────────────────

    @POST
    @Path("/hostedzone/{Id}/rrset")
    public Response changeResourceRecordSets(@PathParam("Id") String id, String body) {
        try {
            String comment = XmlParser.extractFirst(body, "Comment", null);
            List<Map<String, Object>> changes = parseChangeBatch(body);
            ChangeInfo change = service.changeResourceRecordSets(id, changes, comment);
            String xml = new XmlBuilder()
                    .start("ChangeResourceRecordSetsResponse", NS)
                    .raw(xmlChangeInfo(change))
                    .end("ChangeResourceRecordSetsResponse")
                    .build();
            return Response.ok(xml, XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/hostedzone/{Id}/rrset")
    public Response listResourceRecordSets(@PathParam("Id") String id,
                                            @QueryParam("name") String startName,
                                            @QueryParam("type") String startType,
                                            @QueryParam("identifier") String startIdentifier,
                                            @QueryParam("maxitems") @DefaultValue("300") int maxItems) {
        try {
            // The reference reads a type as a refinement of a name, so a type alone has nothing to refine and is
            // refused. AWS answers this one with a code and no message, which is what the empty string carries.
            if (startType != null && !startType.isEmpty() && (startName == null || startName.isEmpty())) {
                throw new AwsException("InvalidInput", "", 400);
            }
            Route53Pagination.requirePositive(maxItems);
            List<ResourceRecordSet> fetched =
                    service.listResourceRecordSets(id, startName, startType, startIdentifier, maxItems + 1);
            boolean truncated = fetched.size() > maxItems;
            List<ResourceRecordSet> records = truncated ? fetched.subList(0, maxItems) : fetched;

            XmlBuilder xml = new XmlBuilder()
                    .start("ListResourceRecordSetsResponse", NS)
                    .start("ResourceRecordSets");
            for (ResourceRecordSet rrs : records) {
                xml.raw(xmlResourceRecordSet(rrs));
            }
            xml.end("ResourceRecordSets")
               .elem("IsTruncated", String.valueOf(truncated));
            if (truncated) {
                ResourceRecordSet next = fetched.get(maxItems);
                String nextName = Route53Service.normalizeRecordName(next.getName());
                xml.elem("NextRecordName", nextName).elem("NextRecordType", next.getType());
                // Name and type only place the next record set on its own when the page did not cut its group.
                if (!records.isEmpty() && sameGroup(records.get(records.size() - 1), next, nextName)) {
                    xml.elem("NextRecordIdentifier", next.getSetIdentifier());
                }
            }
            xml.elem("MaxItems", String.valueOf(maxItems))
               .end("ListResourceRecordSetsResponse");

            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    /** Whether the next record set shares the last listed one's name and type, so paging needs its identifier. */
    private static boolean sameGroup(ResourceRecordSet listed, ResourceRecordSet next, String nextName) {
        return Route53Service.normalizeRecordName(listed.getName()).equals(nextName)
                && listed.getType().equals(next.getType())
                && next.getSetIdentifier() != null && !next.getSetIdentifier().isBlank();
    }

    // ── Changes ───────────────────────────────────────────────────────────────

    @GET
    @Path("/change/{Id}")
    public Response getChange(@PathParam("Id") String id) {
        try {
            ChangeInfo change = service.getChange(id);
            String xml = new XmlBuilder()
                    .start("GetChangeResponse", NS)
                    .raw(xmlChangeInfo(change))
                    .end("GetChangeResponse")
                    .build();
            return Response.ok(xml, XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── Health Checks ─────────────────────────────────────────────────────────

    @POST
    @Path("/healthcheck")
    public Response createHealthCheck(String body) {
        try {
            requireWellFormed(body);
            String callerRef = XmlParser.extractFirst(body, "CallerReference", null);
            if (callerRef == null) {
                throw new AwsException("InvalidInput", "CallerReference is required.", 400);
            }
            HealthCheckConfig cfg = parseHealthCheckConfig(body);
            HealthCheck hc = service.createHealthCheck(callerRef, cfg, healthCheckSettings(body));
            String xml = new XmlBuilder()
                    .start("CreateHealthCheckResponse", NS)
                    .raw(xmlHealthCheck(hc))
                    .end("CreateHealthCheckResponse")
                    .build();
            return Response.created(URI.create("/2013-04-01/healthcheck/" + hc.getId()))
                    .type(XML)
                    .entity(xml)
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/healthcheck/{HealthCheckId}")
    public Response getHealthCheck(@PathParam("HealthCheckId") String id) {
        try {
            HealthCheck hc = service.getHealthCheck(id);
            String xml = new XmlBuilder()
                    .start("GetHealthCheckResponse", NS)
                    .raw(xmlHealthCheck(hc))
                    .end("GetHealthCheckResponse")
                    .build();
            return Response.ok(xml, XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @DELETE
    @Path("/healthcheck/{HealthCheckId}")
    public Response deleteHealthCheck(@PathParam("HealthCheckId") String id) {
        try {
            service.deleteHealthCheck(id);
            return Response.ok("", XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/healthcheck")
    public Response listHealthChecks(@QueryParam("marker") String marker,
                                      @QueryParam("maxitems") @DefaultValue("100") int maxItems) {
        try {
            Route53Pagination.requirePositive(maxItems);
            int pageSize = Math.min(maxItems, 1000);
            Route53Pagination.Page<HealthCheck> page = service.pageHealthChecks(marker, pageSize);

            XmlBuilder xml = new XmlBuilder()
                    .start("ListHealthChecksResponse", NS)
                    .start("HealthChecks");
            for (HealthCheck hc : page.items()) {
                xml.raw(xmlHealthCheck(hc));
            }
            xml.end("HealthChecks")
               .elem("Marker", marker != null ? marker : "")
               .elem("IsTruncated", String.valueOf(page.isTruncated()));
            if (page.isTruncated()) {
                xml.elem("NextMarker", page.nextMarker());
            }
            xml.elem("MaxItems", String.valueOf(maxItems))
               .end("ListHealthChecksResponse");

            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @POST
    @Path("/healthcheck/{HealthCheckId}")
    public Response updateHealthCheck(@PathParam("HealthCheckId") String id, String body) {
        try {
            requireWellFormed(body);
            HealthCheckConfig cfg = parseHealthCheckConfig(body);
            HealthCheck hc = service.updateHealthCheck(id, cfg);
            String xml = new XmlBuilder()
                    .start("UpdateHealthCheckResponse", NS)
                    .raw(xmlHealthCheck(hc))
                    .end("UpdateHealthCheckResponse")
                    .build();
            return Response.ok(xml, XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/healthcheckcount")
    public Response getHealthCheckCount() {
        String xml = new XmlBuilder()
                .start("GetHealthCheckCountResponse", NS)
                .elem("HealthCheckCount", service.getHealthCheckCount())
                .end("GetHealthCheckCountResponse")
                .build();
        return Response.ok(xml, XML).build();
    }

    // ── CIDR collections ──────────────────────────────────────────────────────

    @POST
    @Path("/cidrcollection")
    public Response createCidrCollection(String body) {
        try {
            JsonNode request = Route53RequestShapes.body("CreateCidrCollection", body);
            String callerReference = JsonNodes.asText(request.path("CallerReference"));
            Route53RequestShapes.requireMember("CreateCidrCollection", "CallerReference", callerReference);
            CidrCollection collection =
                    service.createCidrCollection(JsonNodes.asText(request.path("Name")), callerReference);
            String xml = new XmlBuilder()
                    .start("CreateCidrCollectionResponse", NS)
                    .raw(xmlCidrCollection("Collection", collection))
                    .end("CreateCidrCollectionResponse")
                    .build();
            return Response.created(URI.create("/2013-04-01/cidrcollection/" + collection.id()))
                    .type(XML).entity(xml).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @POST
    @Path("/cidrcollection/{CidrCollectionId}")
    public Response changeCidrCollection(@PathParam("CidrCollectionId") String id, String body) {
        try {
            JsonNode request = Route53RequestShapes.body("ChangeCidrCollection", body);
            requireCidrCollectionId(id);
            JsonNode version = request.path("CollectionVersion");
            ChangeInfo change = service.changeCidrCollection(id, version.isNumber() ? version.longValue() : null,
                    cidrChanges(request.path("Changes")));
            String xml = new XmlBuilder()
                    .start("ChangeCidrCollectionResponse", NS)
                    .elem("Id", change.getId())
                    .end("ChangeCidrCollectionResponse")
                    .build();
            return Response.ok(xml, XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @DELETE
    @Path("/cidrcollection/{CidrCollectionId}")
    public Response deleteCidrCollection(@PathParam("CidrCollectionId") String id) {
        try {
            requireCidrCollectionId(id);
            service.deleteCidrCollection(id);
            String xml = new XmlBuilder().start("DeleteCidrCollectionResponse", NS)
                    .end("DeleteCidrCollectionResponse").build();
            return Response.ok(xml, XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/cidrcollection")
    public Response listCidrCollections(@QueryParam("maxresults") String maxResults,
                                        @QueryParam("nexttoken") String nextToken) {
        try {
            return cidrList("ListCidrCollectionsResponse", "CidrCollections",
                    service.listCidrCollections(maxResults, nextToken),
                    collection -> xmlCidrCollection("member", collection));
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/cidrcollection/{CidrCollectionId}")
    public Response listCidrLocations(@PathParam("CidrCollectionId") String id,
                                      @QueryParam("maxresults") String maxResults,
                                      @QueryParam("nexttoken") String nextToken) {
        try {
            requireCidrCollectionId(id);
            return cidrList("ListCidrLocationsResponse", "CidrLocations",
                    service.listCidrLocations(id, maxResults, nextToken),
                    location -> new XmlBuilder().start("member").elem("LocationName", location).end("member").build());
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/cidrcollection/{CidrCollectionId}/cidrblocks")
    public Response listCidrBlocks(@PathParam("CidrCollectionId") String id, @QueryParam("location") String location,
                                   @QueryParam("maxresults") String maxResults,
                                   @QueryParam("nexttoken") String nextToken) {
        try {
            requireCidrCollectionId(id);
            if (location != null) {
                Route53RequestShapes.requireMember("ListCidrBlocks", "LocationName", location);
            }
            return cidrList("ListCidrBlocksResponse", "CidrBlocks",
                    service.listCidrBlocks(id, location, maxResults, nextToken),
                    block -> new XmlBuilder().start("member").elem("CidrBlock", block.block())
                            .elem("LocationName", block.locationName()).end("member").build());
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private static void requireCidrCollectionId(String id) {
        // Route 53 names it id in every operation, also where the member is CollectionId.
        Route53RequestShapes.requireMember("ChangeCidrCollection", "Id", id);
    }

    private static List<CidrCollections.Change> cidrChanges(JsonNode changes) {
        List<CidrCollections.Change> read = new ArrayList<>();
        for (JsonNode change : changes) {
            List<String> blocks = new ArrayList<>();
            change.path("CidrList").forEach(block -> blocks.add(JsonNodes.asText(block)));
            read.add(new CidrCollections.Change(JsonNodes.asText(change.path("LocationName")),
                    JsonNodes.asText(change.path("Action")), blocks));
        }
        if (read.size() > CidrCollections.MAX_CHANGES) {
            String text = read.stream().map(change -> "Change(locationName=" + change.locationName() + ", action="
                    + change.action() + ", cIDRList=" + change.blocks() + ")").toList().toString();
            throw new AwsException("InvalidInput", SmithyValidationErrors.message(List.of(
                    SmithyValidationErrors.Violations.QUOTED.constraint("changes", text,
                            "Member must have length less than or equal to " + CidrCollections.MAX_CHANGES))), 400);
        }
        return read;
    }

    private static <T> Response cidrList(String response, String list, PaginatedResult<T> page,
                                         Function<T, String> xmlItem) {
        XmlBuilder xml = new XmlBuilder().start(response, NS).start(list);
        page.items().forEach(item -> xml.raw(xmlItem.apply(item)));
        xml.end(list).elem("NextToken", page.nextToken()).end(response);
        return Response.ok(xml.build(), XML).build();
    }

    private static String xmlCidrCollection(String element, CidrCollection collection) {
        return new XmlBuilder().start(element)
                .elem("Arn", collection.arn())
                .elem("Id", collection.id())
                .elem("Name", collection.name())
                .elem("Version", collection.version())
                .end(element)
                .build();
    }

    // ── Tags ──────────────────────────────────────────────────────────────────

    @GET
    @Path("/tags/{ResourceType}/{ResourceId}")
    public Response listTagsForResource(@PathParam("ResourceType") String type,
                                         @PathParam("ResourceId") String resourceId) {
        try {
            String xml = new XmlBuilder()
                    .start("ListTagsForResourceResponse", NS)
                    .raw(xmlResourceTagSet(type, resourceId, service.listTagsForResource(type, resourceId)))
                    .end("ListTagsForResourceResponse")
                    .build();
            return Response.ok(xml, XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @POST
    @Path("/tags/{ResourceType}")
    public Response listTagsForResources(@PathParam("ResourceType") String type, String body) {
        try {
            Map<String, List<String>> values = XmlParser.valuesAt(body, List.of(RESOURCE_ID));
            List<String> ids = values == null ? List.of() : values.getOrDefault(RESOURCE_ID, List.of());
            Route53RequestShapes.requireSize("ListTagsForResources", "ResourceIds", ids);
            XmlBuilder xml = new XmlBuilder().start("ListTagsForResourcesResponse", NS).start("ResourceTagSets");
            service.listTagsForResources(type, ids).forEach((id, tags) -> xml.raw(xmlResourceTagSet(type, id, tags)));
            xml.end("ResourceTagSets").end("ListTagsForResourcesResponse");
            return Response.ok(xml.build(), XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private static String xmlResourceTagSet(String type, String resourceId, Map<String, String> tags) {
        XmlBuilder xml = new XmlBuilder()
                .start("ResourceTagSet")
                .elem("ResourceType", type)
                .elem("ResourceId", resourceId)
                .start("Tags");
        for (Map.Entry<String, String> entry : tags.entrySet()) {
            xml.start("Tag")
               .elem("Key", entry.getKey())
               .elem("Value", entry.getValue())
               .end("Tag");
        }
        return xml.end("Tags").end("ResourceTagSet").build();
    }

    @POST
    @Path("/tags/{ResourceType}/{ResourceId}")
    public Response changeTagsForResource(@PathParam("ResourceType") String type,
                                           @PathParam("ResourceId") String resourceId,
                                           String body) {
        try {
            requireWellFormed(body);
            List<Map<String, String>> addTags = XmlParser.extractGroups(body, "Tag").stream()
                    .filter(g -> g.containsKey("Key"))
                    .map(g -> Map.of("Key", g.get("Key"), "Value", g.getOrDefault("Value", "")))
                    .toList();
            List<String> removeTagKeys = parseRemoveTagKeys(body);
            service.changeTagsForResource(type, resourceId, addTags, removeTagKeys);
            String xml = new XmlBuilder()
                    .start("ChangeTagsForResourceResponse", NS)
                    .end("ChangeTagsForResourceResponse")
                    .build();
            return Response.ok(xml, XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // ── Limits ────────────────────────────────────────────────────────────────

    @GET
    @Path("/accountlimit/{Type}")
    public Response getAccountLimit(@PathParam("Type") String type) {
        long value = switch (type) {
            case "MAX_HEALTH_CHECKS_BY_OWNER" -> 200L;
            case "MAX_HOSTED_ZONES_BY_OWNER" -> 500L;
            case "MAX_REUSABLE_DELEGATION_SETS_BY_OWNER" -> 100L;
            case "MAX_TRAFFIC_POLICY_INSTANCES_BY_OWNER" -> 5L;
            case "MAX_TRAFFIC_POLICIES_BY_OWNER" -> 50L;
            default -> 100L;
        };
        String xml = new XmlBuilder()
                .start("GetAccountLimitResponse", NS)
                .start("Limit")
                .elem("Type", type)
                .elem("Value", value)
                .end("Limit")
                .elem("Count", "MAX_REUSABLE_DELEGATION_SETS_BY_OWNER".equals(type) ? service.getReusableDelegationSetCount() : 0L)
                .end("GetAccountLimitResponse")
                .build();
        return Response.ok(xml, XML).build();
    }

    @GET
    @Path("/healthcheck/{HealthCheckId}/status")
    public Response getHealthCheckStatus(@PathParam("HealthCheckId") String id) {
        try {
            service.getHealthCheck(id);
            String now = Instant.now().toString();
            String xml = new XmlBuilder()
                    .start("GetHealthCheckStatusResponse", NS)
                    .start("HealthCheckObservations")
                    .start("HealthCheckObservation")
                    .elem("IPAddress", "1.2.3.4")
                    .elem("Region", "us-east-1") // partition-literal: health-check observation fixture
                    .start("StatusReport")
                    .elem("Status", "Success: HTTP Status Code 200, OK")
                    .elem("CheckedTime", now)
                    .end("StatusReport")
                    .end("HealthCheckObservation")
                    .end("HealthCheckObservations")
                    .end("GetHealthCheckStatusResponse")
                    .build();
            return Response.ok(xml, XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/hostedzone/{Id}/dnssec")
    public Response getDnssec(@PathParam("Id") String id) {
        try {
            service.getHostedZone(id);
            String xml = new XmlBuilder()
                    .start("GetDNSSECResponse", NS)
                    .start("Status")
                    .elem("ServeSignature", "NOT_SIGNING")
                    .elem("StatusMessage", "Zone is not signing")
                    .end("Status")
                    .start("KeySigningKeys")
                    .end("KeySigningKeys")
                    .end("GetDNSSECResponse")
                    .build();
            return Response.ok(xml, XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    @GET
    @Path("/hostedzonelimit/{HostedZoneId}/{Type}")
    public Response getHostedZoneLimit(@PathParam("HostedZoneId") String zoneId,
                                        @PathParam("Type") String type) {
        try {
            service.getHostedZone(zoneId);
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
        long value = switch (type) {
            case "MAX_RRSETS_BY_ZONE" -> 10000L;
            case "MAX_VPCS_ASSOCIATED_BY_ZONE" -> 100L;
            default -> 100L;
        };
        String xml = new XmlBuilder()
                .start("GetHostedZoneLimitResponse", NS)
                .start("Limit")
                .elem("Type", type)
                .elem("Value", value)
                .end("Limit")
                .elem("Count", 0L)
                .end("GetHostedZoneLimitResponse")
                .build();
        return Response.ok(xml, XML).build();
    }

    // ── XML builders ──────────────────────────────────────────────────────────

    private String xmlHostedZone(HostedZone zone) {
        return new XmlBuilder()
                .start("HostedZone")
                .elem("Id", "/hostedzone/" + zone.getId())
                .elem("Name", zone.getName())
                .elem("CallerReference", zone.getCallerReference())
                .start("Config")
                .elem("Comment", zone.getComment())
                .elem("PrivateZone", String.valueOf(zone.isPrivateZone()))
                .end("Config")
                .elem("ResourceRecordSetCount", zone.getResourceRecordSetCount())
                .end("HostedZone")
                .build();
    }

    private String xmlChangeInfo(ChangeInfo change) {
        return new XmlBuilder()
                .start("ChangeInfo")
                .elem("Id", "/change/" + change.getId())
                .elem("Status", change.getStatus())
                .elem("SubmittedAt", change.getSubmittedAt())
                .elem("Comment", change.getComment())
                .end("ChangeInfo")
                .build();
    }

    private String xmlDelegationSet(DelegationSet set) {
        XmlBuilder xml = new XmlBuilder().start("DelegationSet")
                .elem("Id", set.id() == null ? null : "/delegationset/" + set.id()).elem("CallerReference", set.callerReference())
                .start("NameServers");
        for (String ns : set.nameServers()) {
            xml.elem("NameServer", ns);
        }
        return xml.end("NameServers").end("DelegationSet").build();
    }

    private String xmlVpcAssociation(VpcAssociation association) {
        return new XmlBuilder()
                .start("VPC")
                .elem("VPCRegion", association.getVpcRegion())
                .elem("VPCId", association.getVpcId())
                .end("VPC")
                .build();
    }

    private String xmlVpcAssociations(List<VpcAssociation> associations) {
        if (associations == null || associations.isEmpty()) {
            return "";
        }
        XmlBuilder xml = new XmlBuilder().start("VPCs");
        for (VpcAssociation association : associations) {
            xml.raw(xmlVpcAssociation(association));
        }
        return xml.end("VPCs").build();
    }

    private static String authorizationToken(VpcAssociation association) {
        return association.getVpcId() + ":" + association.getVpcRegion();
    }

    private String xmlHostedZoneSummary(HostedZone zone) {
        return new XmlBuilder()
                .start("HostedZoneSummary")
                .elem("HostedZoneId", zone.getId())
                .elem("Name", zone.getName())
                .start("Owner")
                .elem("OwningAccount", service.ownerAccountId(zone))
                .end("Owner")
                .end("HostedZoneSummary")
                .build();
    }

    private String xmlResourceRecordSet(ResourceRecordSet rrs) {
        XmlBuilder xml = new XmlBuilder()
                .start("ResourceRecordSet")
                .elem("Name", Route53Service.normalizeRecordName(rrs.getName()))
                .elem("Type", rrs.getType());
        if (rrs.getSetIdentifier() != null) xml.elem("SetIdentifier", rrs.getSetIdentifier());
        if (rrs.getWeight() != null) xml.elem("Weight", rrs.getWeight());
        if (rrs.getRegion() != null) xml.elem("Region", rrs.getRegion());
        if (rrs.getFailover() != null) xml.elem("Failover", rrs.getFailover());
        if (rrs.getMultiValueAnswer() != null) {
            xml.elem("MultiValueAnswer", rrs.getMultiValueAnswer());
        }
        if (rrs.getTtl() != null) xml.elem("TTL", rrs.getTtl());
        if (rrs.getRecords() != null && !rrs.getRecords().isEmpty()) {
            xml.start("ResourceRecords");
            for (ResourceRecord r : rrs.getRecords()) {
                xml.start("ResourceRecord").elem("Value", r.getValue()).end("ResourceRecord");
            }
            xml.end("ResourceRecords");
        }
        if (rrs.getAliasTarget() != null) {
            AliasTarget at = rrs.getAliasTarget();
            xml.start("AliasTarget")
               .elem("HostedZoneId", at.getHostedZoneId())
               .elem("DNSName", at.getDnsName())
               .elem("EvaluateTargetHealth", String.valueOf(at.isEvaluateTargetHealth()))
               .end("AliasTarget");
        }
        if (rrs.getHealthCheckId() != null) xml.elem("HealthCheckId", rrs.getHealthCheckId());
        if (rrs.getCidrRoutingConfig() != null) {
            xml.start("CidrRoutingConfig")
               .elem("CollectionId", rrs.getCidrRoutingConfig().collectionId())
               .elem("LocationName", rrs.getCidrRoutingConfig().locationName())
               .end("CidrRoutingConfig");
        }
        xml.end("ResourceRecordSet");
        return xml.build();
    }

    private String xmlHealthCheck(HealthCheck hc) {
        XmlBuilder xml = new XmlBuilder()
                .start("HealthCheck")
                .elem("Id", hc.getId())
                .elem("CallerReference", hc.getCallerReference());
        if (hc.getConfig() != null) {
            HealthCheckConfig cfg = hc.getConfig();
            xml.start("HealthCheckConfig")
               .elem("Type", cfg.getType())
               .elem("IPAddress", cfg.getIpAddress())
               .elem("Port", cfg.getPort() != null ? String.valueOf(cfg.getPort()) : null)
               .elem("ResourcePath", cfg.getResourcePath())
               .elem("FullyQualifiedDomainName", cfg.getFullyQualifiedDomainName())
               .elem("RequestInterval",
                       cfg.getRequestInterval() != null ? String.valueOf(cfg.getRequestInterval()) : null)
               .elem("FailureThreshold",
                       cfg.getFailureThreshold() != null ? String.valueOf(cfg.getFailureThreshold()) : null)
               .end("HealthCheckConfig");
        }
        xml.elem("HealthCheckVersion", hc.getHealthCheckVersion())
           .end("HealthCheck");
        return xml.build();
    }

    private Response xmlErrorResponse(AwsException e) {
        String xml = new XmlBuilder()
                .start("ErrorResponse", NS)
                .start("Error")
                .elem("Type", "Sender")
                .elem("Code", e.getErrorCode())
                .elem("Message", e.getMessage())
                .end("Error")
                .elem("RequestId", "00000000-0000-0000-0000-000000000000")
                .end("ErrorResponse")
                .build();
        return Response.status(e.getHttpStatus()).type(XML).entity(xml).build();
    }

    // ── Request parsers ───────────────────────────────────────────────────────

    /** Refuses a cut-off body, of which the parsers would keep what they read before the error; an empty one passes. */
    private static void requireWellFormed(String body) {
        if (XmlBodies.isMalformed(body)) {
            throw Route53RequestShapes.invalidInput("The XML you provided was not well-formed.");
        }
    }

    /**
     * The VPC a request names, read only where Route 53's schema puts it, its {@code VPCId} and {@code VPCRegion} in
     * the {@code VPC} below the request's root, refusing a second {@code VPC} or a second copy of either, as a change
     * batch's elements are refused. IAM reads {@code route53:VPCs} from these same elements, through the members the
     * generated condition key table names, so both read one VPC. Null when the request names none.
     */
    private VpcAssociation parseVpcAssociation(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        boolean named = false;
        String vpcId = null;
        String vpcRegion = null;
        try {
            XMLStreamReader r = XmlParser.newStreamReader(body);
            Deque<String> open = new ArrayDeque<>();
            boolean rootOpen = false;
            Set<String> read = new HashSet<>();
            while (r.hasNext()) {
                int event = r.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    if (!rootOpen) {
                        rootOpen = true;
                        continue;
                    }
                    String name = r.getLocalName();
                    if (open.isEmpty() && "VPC".equals(name)) {
                        readOnce(read, name);
                        named = true;
                    } else if (open.size() == 1 && "VPC".equals(open.peekLast())
                            && ("VPCId".equals(name) || "VPCRegion".equals(name))) {
                        readOnce(read, name);
                        String text = r.getElementText();
                        if ("VPCId".equals(name)) {
                            vpcId = text;
                        } else {
                            vpcRegion = text;
                        }
                        continue;
                    }
                    open.addLast(name);
                } else if (event == XMLStreamConstants.END_ELEMENT && !open.isEmpty()) {
                    open.pollLast();
                }
            }
            r.close();
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InvalidInput", "The XML you provided was not well-formed.", 400);
        }
        if (!named) {
            return null;
        }
        // AWS requires VPCId and VPCRegion together whenever VPC is present; a
        // half-populated element must not mark the zone private.
        if (vpcId == null || vpcId.isEmpty() || vpcRegion == null || vpcRegion.isEmpty()) {
            throw new AwsException(
                    "InvalidInput", "VPCId and VPCRegion are both required when VPC is specified.", 400);
        }
        return new VpcAssociation(vpcId, vpcRegion);
    }

    /**
     * Parses the VPC element for the association operations, where AWS marks VPC as a
     * required member — unlike CreateHostedZone, where its absence just means a public zone.
     */
    private VpcAssociation requireVpcAssociation(String body) {
        VpcAssociation vpc = requireVpcAssociationWithoutRegionCheck(body);
        requireModelledVpcRegion(vpc.getVpcRegion());
        return vpc;
    }

    /**
     * Same as {@link #requireVpcAssociation}, but skips the enum check: used by disassociate,
     * where the target may be a legacy-persisted association whose region has since left
     * VPC_REGIONS (or predates the enum check entirely). Rejecting the lookup here would strand
     * that association — impossible to remove without deleting the whole hosted zone.
     */
    private VpcAssociation requireVpcAssociationWithoutRegionCheck(String body) {
        VpcAssociation vpc = parseVpcAssociation(body);
        if (vpc == null) {
            throw new AwsException("InvalidInput", "VPC is required.", 400);
        }
        return vpc;
    }

    /**
     * Rejects a VPCRegion outside the modelled enum. Without this the association is stored
     * under a region that can never be matched again, so the associate reports success while
     * the later disassociate and ListHostedZonesByVPC silently miss it.
     */
    private static void requireModelledVpcRegion(String vpcRegion) {
        if (!Route53VpcRegions.VPC_REGIONS.contains(vpcRegion)) {
            throw new AwsException("InvalidInput",
                    "Invalid value '" + vpcRegion + "' at 'VPCRegion' failed to satisfy constraint: "
                            + "Member must satisfy enum value set.", 400);
        }
    }

    private static void requireExactlyOneRecordShape(String action, ResourceRecordSet rrs, boolean hasRecords) {
        boolean hasAlias = rrs.getAliasTarget() != null;
        boolean hasTtl = rrs.getTtl() != null;
        String found;
        if (hasAlias && (hasTtl || hasRecords)) {
            found = "more than one";
        } else if (!hasAlias && !(hasTtl && hasRecords)) {
            found = "none";
        } else {
            return;
        }
        throw new AwsException("InvalidInput",
                "Invalid request: Expected exactly one of [AliasTarget, all of [TTL, and ResourceRecords], "
                        + "or TrafficPolicyInstanceId], but found " + found + " in Change with [Action=" + action
                        + ", Name=" + rrs.getName() + ", Type=" + rrs.getType()
                        + ", SetIdentifier=" + rrs.getSetIdentifier() + "]", 400);
    }

    /**
     * Parses the ChangeBatch XML using StAX to correctly handle multiple Change elements,
     * each containing a ResourceRecordSet with its own set of ResourceRecord/Value children.
     */
    private List<Map<String, Object>> parseChangeBatch(String body) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (body != null && !body.isEmpty()) {
            parseChangeBatchInto(body, result);
        }
        if (result.isEmpty()) {
            throw new AwsException("InvalidInput",
                    "Invalid XML ; cvc-complex-type.2.4.b: The content of element 'Changes' is not complete. "
                            + "One of '{\"" + NS + "\":Change}' is expected.", 400);
        }
        return result;
    }

    /**
     * Reads each element only where Route 53's schema puts it below the request's root, so an element of the same
     * name anywhere else (a {@code Name} inside a {@code GeoLocation}) is skipped, and refuses a second copy of an
     * element a change, record set or alias target holds once. IAM reads the batch's condition keys from these same
     * elements, through the request members the generated condition key table names, so both read one batch.
     */
    private void parseChangeBatchInto(String body, List<Map<String, Object>> result) {
        try {
            XMLStreamReader r = XmlParser.newStreamReader(body);
            Deque<String> open = new ArrayDeque<>();
            boolean rootOpen = false;
            String currentAction = null;
            ResourceRecordSet currentRrs = null;
            List<ResourceRecord> currentRecords = null;
            AliasTarget currentAlias = null;
            Set<String> changeRead = new HashSet<>();
            Set<String> recordSetRead = new HashSet<>();
            Set<String> aliasRead = new HashSet<>();
            Map<String, String> cidrRouting = new HashMap<>();

            while (r.hasNext()) {
                int event = r.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    if (!rootOpen) {
                        rootOpen = true;
                        continue;
                    }
                    String name = r.getLocalName();
                    switch (String.join("/", open)) {
                        case CHANGES -> {
                            if ("Change".equals(name)) {
                                currentAction = null;
                                currentRrs = null;
                                currentRecords = null;
                                changeRead.clear();
                            }
                        }
                        case CHANGE -> {
                            if ("Action".equals(name)) {
                                readOnce(changeRead, name);
                                currentAction = r.getElementText();
                                if (!CHANGE_ACTIONS.contains(currentAction)) {
                                    throw new AwsException("InvalidInput",
                                            "Invalid value '" + currentAction + "' at 'Action' failed to satisfy "
                                                    + "constraint: Member must satisfy enum value set.", 400);
                                }
                                continue;
                            }
                            if ("ResourceRecordSet".equals(name)) {
                                readOnce(changeRead, name);
                                currentRrs = new ResourceRecordSet();
                                currentRecords = new ArrayList<>();
                                recordSetRead.clear();
                            }
                        }
                        case RECORD_SET -> {
                            if (RECORD_SET_TEXT.contains(name)) {
                                readOnce(recordSetRead, name);
                                readRecordSetText(currentRrs, name, r.getElementText());
                                continue;
                            }
                            if ("ResourceRecords".equals(name)) {
                                readOnce(recordSetRead, name);
                            } else if ("AliasTarget".equals(name)) {
                                readOnce(recordSetRead, name);
                                currentAlias = new AliasTarget();
                                aliasRead.clear();
                            } else if ("CidrRoutingConfig".equals(name)) {
                                readOnce(recordSetRead, name);
                                cidrRouting.clear();
                            }
                        }
                        case RESOURCE_RECORD -> {
                            if ("Value".equals(name)) {
                                currentRecords.add(new ResourceRecord(r.getElementText()));
                                continue;
                            }
                        }
                        case CIDR_ROUTING -> {
                            if (CIDR_ROUTING_TEXT.contains(name)) {
                                if (cidrRouting.putIfAbsent(name, r.getElementText()) != null) {
                                    throw unexpectedElement(name);
                                }
                                continue;
                            }
                            throw unexpectedElement(name);
                        }
                        case ALIAS_TARGET -> {
                            if (ALIAS_TARGET_TEXT.contains(name)) {
                                readOnce(aliasRead, name);
                                String text = r.getElementText();
                                switch (name) {
                                    case "HostedZoneId" -> currentAlias.setHostedZoneId(text);
                                    case "DNSName" -> currentAlias.setDnsName(text);
                                    default -> currentAlias.setEvaluateTargetHealth("true".equalsIgnoreCase(text));
                                }
                                continue;
                            }
                        }
                        default -> {
                        }
                    }
                    open.addLast(name);
                } else if (event == XMLStreamConstants.END_ELEMENT && !open.isEmpty()) {
                    String name = open.pollLast();
                    switch (String.join("/", open)) {
                        case RECORD_SET -> {
                            if ("AliasTarget".equals(name)) {
                                currentRrs.setAliasTarget(currentAlias);
                                currentAlias = null;
                            } else if ("CidrRoutingConfig".equals(name)) {
                                if (cidrRouting.size() != CIDR_ROUTING_TEXT.size()) {
                                    throw new AwsException("InvalidInput",
                                            "CidrRoutingConfig requires a CollectionId and a LocationName.", 400);
                                }
                                currentRrs.setCidrRoutingConfig(new CidrRoutingConfig(
                                        cidrRouting.get("CollectionId"), cidrRouting.get("LocationName")));
                            }
                        }
                        case CHANGE -> {
                            if ("ResourceRecordSet".equals(name)) {
                                if (currentRrs.getName() == null || currentRrs.getType() == null) {
                                    throw new AwsException("InvalidInput",
                                            "ResourceRecordSet is missing a required Name or Type element.", 400);
                                }
                                boolean hasRecords = !currentRecords.isEmpty();
                                if (hasRecords) {
                                    currentRrs.setRecords(currentRecords);
                                }
                                requireExactlyOneRecordShape(currentAction, currentRrs, hasRecords);
                            }
                        }
                        case CHANGES -> {
                            if ("Change".equals(name)) {
                                if (currentAction == null || currentRrs == null) {
                                    throw new AwsException("InvalidInput",
                                            "Change is missing a required Action or ResourceRecordSet element.",
                                            400);
                                }
                                Map<String, Object> change = new HashMap<>();
                                change.put("action", currentAction);
                                change.put("rrs", currentRrs);
                                result.add(change);
                                currentAction = null;
                                currentRrs = null;
                                currentRecords = null;
                            }
                        }
                        default -> {
                        }
                    }
                }
            }
            r.close();
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InvalidInput", "The XML you provided was not well-formed.", 400);
        }
    }

    /** Sets the record set's {@code element} from its text, refusing a TTL, weight or answer flag that is not one. */
    private static void readRecordSetText(ResourceRecordSet rrs, String element, String text) {
        switch (element) {
            case "Name" -> rrs.setName(text.endsWith(".") ? text : text + ".");
            case "Type" -> rrs.setType(text);
            case "TTL" -> rrs.setTtl(longElement(element, text));
            case "SetIdentifier" -> rrs.setSetIdentifier(text);
            case "MultiValueAnswer" -> {
                if (!"true".equals(text) && !"false".equals(text)) {
                    throw new AwsException("InvalidInput", "MultiValueAnswer must be true or false.", 400);
                }
                rrs.setMultiValueAnswer(Boolean.valueOf(text));
            }
            case "Weight" -> rrs.setWeight(longElement(element, text));
            case "Region" -> rrs.setRegion(text);
            case "Failover" -> rrs.setFailover(text);
            default -> rrs.setHealthCheckId(text);
        }
    }

    private static long longElement(String element, String text) {
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidInput", "Invalid value '" + text + "' at '" + element
                    + "' failed to satisfy constraint: Member must be a valid long.", 400);
        }
    }

    /** Records {@code element} as read in the element holding it, refusing a second copy, as Route 53's schema does. */
    private static void readOnce(Set<String> read, String element) {
        if (!read.add(element)) {
            throw unexpectedElement(element);
        }
    }

    private static AwsException unexpectedElement(String element) {
        return new AwsException("InvalidInput", "Invalid XML ; cvc-complex-type.2.4.a: Invalid content was found "
                + "starting with element '{\"" + NS + "\":" + element + "}'.", 400);
    }

    private HealthCheckConfig parseHealthCheckConfig(String body) {
        HealthCheckConfig cfg = new HealthCheckConfig();
        cfg.setType(XmlParser.extractFirst(body, "Type", null));
        cfg.setIpAddress(XmlParser.extractFirst(body, "IPAddress", null));
        cfg.setPort(integerElement(body, "Port"));
        cfg.setResourcePath(XmlParser.extractFirst(body, "ResourcePath", null));
        cfg.setFullyQualifiedDomainName(XmlParser.extractFirst(body, "FullyQualifiedDomainName", null));
        cfg.setRequestInterval(integerElement(body, "RequestInterval"));
        cfg.setFailureThreshold(integerElement(body, "FailureThreshold"));
        return cfg;
    }

    private static Integer integerElement(String body, String name) {
        String value = XmlParser.extractFirst(body, name, null);
        if (value == null) {
            return null;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidInput", "Invalid value for " + name + ": " + value, 400);
        }
    }

    /**
     * The create request's settings in a canonical form, so a retry can be told from a different
     * request: every value under {@code HealthCheckConfig} as {@code path=value}, sorted, because
     * {@code Regions} and {@code ChildHealthChecks} are sets. An omitted {@code RequestInterval} or
     * {@code FailureThreshold} counts as AWS's default (30 and 3), except for {@code RECOVERY_CONTROL},
     * which takes neither, so stating the default explicitly is still the same request.
     */
    static String healthCheckSettings(String body) {
        // Null for malformed XML as well as a missing element; HealthCheckConfig is required either way.
        XmlParser.XmlElement config = XmlParser.extractElementTree(body, "HealthCheckConfig");
        if (config == null) {
            throw new AwsException("InvalidInput", "Could not parse the request body.", 400);
        }
        List<String> entries = new ArrayList<>();
        collectSettings(config, "", entries);
        if (!entries.contains("Type=RECOVERY_CONTROL")) {
            addDefault(entries, "RequestInterval", "30");
            addDefault(entries, "FailureThreshold", "3");
        }
        entries.sort(null);
        return String.join("\n", entries);
    }

    private static void collectSettings(XmlParser.XmlElement element, String prefix, List<String> entries) {
        for (XmlParser.XmlElement child : element.children()) {
            String path = prefix + child.name();
            if (!child.text().isEmpty()) {
                entries.add(path + "=" + child.text());
            }
            collectSettings(child, path + "/", entries);
        }
    }

    private static void addDefault(List<String> entries, String name, String value) {
        if (entries.stream().noneMatch(entry -> entry.startsWith(name + "="))) {
            entries.add(name + "=" + value);
        }
    }

    /**
     * Parses Key elements that appear inside a RemoveTagKeys block only.
     * Uses StAX to avoid matching Key elements from AddTags.
     */
    /** The keys the request's RemoveTagKeys lists, as the API reference models them. */
    private List<String> parseRemoveTagKeys(String body) {
        Map<String, List<String>> keys = XmlParser.valuesAt(body, List.of("RemoveTagKeys.Key"));
        return keys == null ? new ArrayList<>() : new ArrayList<>(keys.getOrDefault("RemoveTagKeys.Key", List.of()));
    }
}
