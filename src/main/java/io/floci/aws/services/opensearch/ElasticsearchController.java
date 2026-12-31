package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceLinkedRoles;
import io.floci.aws.services.opensearch.model.ReservedInstance;
import io.floci.aws.services.opensearch.model.ReservedInstanceOffering;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.stream.IntStream;

/**
 * Legacy Amazon Elasticsearch Service API ({@code 2015-01-01}), still used by
 * {@code aws es} and Terraform's {@code aws_elasticsearch_domain}. It addresses
 * the same domains as the OpenSearch API, so every operation delegates to
 * {@link OpenSearchController} and only renames the members the legacy model
 * spells differently: {@code ElasticsearchVersion} / {@code EngineVersion} and
 * {@code ElasticsearchClusterConfig} / {@code ClusterConfig}. The legacy version
 * is bare ({@code 7.10}) where the store holds {@code Elasticsearch_7.10}, and
 * legacy instance types end in {@code .elasticsearch} where the store holds {@code .search}.
 * The Reserved Instance operations, which Floci serves in this API only, read
 * {@link OpenSearchReservedInstanceService}.
 */
@Path("/2015-01-01")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class ElasticsearchController {

    private static final String ES_PREFIX = "Elasticsearch_";
    private static final String OS_PREFIX = "OpenSearch_";
    private static final String LEGACY_SUFFIX = ".elasticsearch";
    private static final String SEARCH_SUFFIX = ".search";
    /** The legacy API always creates an Elasticsearch domain; 7.10 is the newest Floci serves. */
    private static final String DEFAULT_VERSION = ES_PREFIX + "7.10";
    private static final int MAX_PAGE = 100;
    private static final int MAX_TOKEN_LENGTH = 8192;
    private static final List<String> CLONE_OPTIONS =
            List.of("TrafficSplitOptions", "CutoverOptions", "RetentionOptions");
    /** The principal the legacy API's service-linked role belongs to. */
    private static final String SERVICE_PRINCIPAL = ServicePrincipals.of("es");

    private final OpenSearchController delegate;
    private final OpenSearchService service;
    private final OpenSearchReservedInstanceService reservedInstances;
    private final IamService iamService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public ElasticsearchController(OpenSearchService service, OpenSearchVpcEndpointService vpcEndpoints,
                                   OpenSearchReservedInstanceService reservedInstances,
                                   IamService iamService,
                                   RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.delegate = new OpenSearchController(service, vpcEndpoints, regionResolver, objectMapper);
        this.service = service;
        this.reservedInstances = reservedInstances;
        this.iamService = iamService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/es/domain")
    public Response createElasticsearchDomain(@Context HttpHeaders headers, String body) {
        return toLegacy(delegate.createDomain(headers, toOpenSearch(body, true)));
    }

    @GET
    @Path("/es/domain/{domainName}")
    public Response describeElasticsearchDomain(@Context HttpHeaders headers,
                                                @PathParam("domainName") String domainName) {
        return toLegacy(delegate.describeDomain(headers, domainName));
    }

    @POST
    @Path("/es/domain-info")
    public Response describeElasticsearchDomains(@Context HttpHeaders headers, String body) {
        return toLegacy(delegate.describeDomains(headers, body));
    }

    @GET
    @Path("/domain")
    public Response listDomainNames(@Context HttpHeaders headers,
                                    @QueryParam("engineType") String engineType) {
        return delegate.listDomainNames(headers, engineType);
    }

    @GET
    @Path("/es/domain/{domainName}/config")
    public Response describeElasticsearchDomainConfig(@Context HttpHeaders headers,
                                                      @PathParam("domainName") String domainName) {
        return toLegacy(delegate.describeDomainConfig(headers, domainName));
    }

    @POST
    @Path("/es/domain/{domainName}/config")
    public Response updateElasticsearchDomainConfig(@Context HttpHeaders headers,
                                                    @PathParam("domainName") String domainName,
                                                    String body) {
        return toLegacy(delegate.updateDomainConfig(headers, domainName, toOpenSearch(body, false)));
    }

    @DELETE
    @Path("/es/domain/{domainName}")
    public Response deleteElasticsearchDomain(@Context HttpHeaders headers,
                                              @PathParam("domainName") String domainName) {
        return toLegacy(delegate.deleteDomain(headers, domainName));
    }

    @POST
    @Path("/tags")
    public Response addTags(@Context HttpHeaders headers, String body) {
        return delegate.addTags(headers, body);
    }

    @GET
    @Path("/tags/")
    public Response listTags(@Context HttpHeaders headers, @QueryParam("arn") String arn) {
        return delegate.listTags(headers, arn);
    }

    @POST
    @Path("/tags-removal")
    public Response removeTags(@Context HttpHeaders headers, String body) {
        return delegate.removeTags(headers, body);
    }

    // ── VPC endpoints ────────────────────────────────────────────────────────

    @POST
    @Path("/es/vpcEndpoints")
    public Response createVpcEndpoint(@Context HttpHeaders headers, String body) {
        return toLegacyVpcEndpoint(delegate.createVpcEndpoint(headers, withoutEgress(body)));
    }

    @POST
    @Path("/es/vpcEndpoints/describe")
    public Response describeVpcEndpoints(@Context HttpHeaders headers, String body) {
        return toLegacyVpcEndpoint(delegate.describeVpcEndpoints(headers, body));
    }

    @POST
    @Path("/es/vpcEndpoints/update")
    public Response updateVpcEndpoint(@Context HttpHeaders headers, String body) {
        return toLegacyVpcEndpoint(delegate.updateVpcEndpoint(headers, withoutEgress(body)));
    }

    @DELETE
    @Path("/es/vpcEndpoints/{vpcEndpointId}")
    public Response deleteVpcEndpoint(@Context HttpHeaders headers, @PathParam("vpcEndpointId") String vpcEndpointId) {
        return delegate.deleteVpcEndpoint(headers, vpcEndpointId);
    }

    @GET
    @Path("/es/vpcEndpoints")
    public Response listVpcEndpoints(@Context HttpHeaders headers) {
        return delegate.listVpcEndpoints(headers);
    }

    @GET
    @Path("/es/domain/{domainName}/vpcEndpoints")
    public Response listVpcEndpointsForDomain(@Context HttpHeaders headers,
                                              @PathParam("domainName") String domainName) {
        return delegate.listVpcEndpointsForDomain(headers, domainName);
    }

    @POST
    @Path("/es/domain/{domainName}/authorizeVpcEndpointAccess")
    public Response authorizeVpcEndpointAccess(@Context HttpHeaders headers,
                                               @PathParam("domainName") String domainName, String body) {
        return delegate.authorizeVpcEndpointAccess(headers, domainName, withoutService(body));
    }

    @POST
    @Path("/es/domain/{domainName}/revokeVpcEndpointAccess")
    public Response revokeVpcEndpointAccess(@Context HttpHeaders headers,
                                            @PathParam("domainName") String domainName, String body) {
        return delegate.revokeVpcEndpointAccess(headers, domainName, withoutService(body));
    }

    /** The legacy model has no {@code ServiceOptions} in a principal. */
    @GET
    @Path("/es/domain/{domainName}/listVpcEndpointAccess")
    public Response listVpcEndpointAccess(@Context HttpHeaders headers, @PathParam("domainName") String domainName) {
        Response response = delegate.listVpcEndpointAccess(headers, domainName);
        ((ObjectNode) response.getEntity()).path("AuthorizedPrincipalList")
                .forEach(principal -> ((ObjectNode) principal).remove("ServiceOptions"));
        return response;
    }

    // ── Versions and instance types ──────────────────────────────────────────

    @GET
    @Path("/es/versions")
    public Response listElasticsearchVersions(@QueryParam("maxResults") String maxResults,
                                              @QueryParam("nextToken") String nextToken) {
        return page("ElasticsearchVersions", OpenSearchVersions.supportedVersions().stream()
                .map(ElasticsearchController::toLegacyVersion).toList(), "versions", maxResults, nextToken);
    }

    @GET
    @Path("/es/compatibleVersions")
    public Response getCompatibleElasticsearchVersions(@Context HttpHeaders headers,
                                                       @QueryParam("domainName") String domainName) {
        Response response = delegate.getCompatibleVersions(headers, domainName);
        ObjectNode body = (ObjectNode) response.getEntity();
        rename(body, "CompatibleVersions", "CompatibleElasticsearchVersions");
        for (JsonNode versions : body.path("CompatibleElasticsearchVersions")) {
            ObjectNode entry = (ObjectNode) versions;
            entry.put("SourceVersion", toLegacyVersion(JsonNodes.asText(entry.path("SourceVersion"))));
            JsonNode targets = entry.remove("TargetVersions");
            ArrayNode legacyTargets = entry.putArray("TargetVersions");
            targets.forEach(target -> legacyTargets.add(toLegacyVersion(JsonNodes.asText(target))));
        }
        return response;
    }

    @GET
    @Path("/es/instanceTypes/{version}")
    public Response listElasticsearchInstanceTypes(@Context HttpHeaders headers,
                                                   @PathParam("version") String version,
                                                   @QueryParam("domainName") String domainName,
                                                   @QueryParam("maxResults") String maxResults,
                                                   @QueryParam("nextToken") String nextToken) {
        requireDomain(headers, domainName);
        String engineVersion = toEngineVersion(version);
        return page("ElasticsearchInstanceTypes", OpenSearchInstanceTypes.listFor(engineVersion).stream()
                .map(type -> swapSuffix(type, SEARCH_SUFFIX, LEGACY_SUFFIX)).toList(),
                "instanceTypes/" + engineVersion, maxResults, nextToken);
    }

    @GET
    @Path("/es/instanceTypeLimits/{version}/{instanceType}")
    public Response describeElasticsearchInstanceTypeLimits(@Context HttpHeaders headers,
                                                            @PathParam("version") String version,
                                                            @PathParam("instanceType") String instanceType,
                                                            @QueryParam("domainName") String domainName) {
        requireDomain(headers, domainName);
        return delegate.describeInstanceTypeLimits(headers, toEngineVersion(version),
                swapSuffix(instanceType, LEGACY_SUFFIX, SEARCH_SUFFIX));
    }

    // ── Upgrades and configuration changes ───────────────────────────────────

    @POST
    @Path("/es/upgradeDomain")
    public Response upgradeElasticsearchDomain(@Context HttpHeaders headers, String body) {
        ObjectNode request = readObject(body);
        String target = JsonNodes.asText(request.path("TargetVersion"), null);
        request.put("TargetVersion", toEngineVersion(target));
        Response response = delegate.upgradeDomain(headers, request.toString());
        ObjectNode upgrade = (ObjectNode) response.getEntity();
        upgrade.remove("UpgradeId");
        upgrade.put("TargetVersion", toLegacyVersion(JsonNodes.asText(upgrade.path("TargetVersion"))));
        return response;
    }

    @GET
    @Path("/es/upgradeDomain/{domainName}/history")
    public Response getUpgradeHistory(@PathParam("domainName") String domainName) {
        return delegate.getUpgradeHistory(domainName);
    }

    @GET
    @Path("/es/upgradeDomain/{domainName}/status")
    public Response getUpgradeStatus(@PathParam("domainName") String domainName) {
        return delegate.getUpgradeStatus(domainName);
    }

    @GET
    @Path("/es/domain/{domainName}/progress")
    public Response describeDomainChangeProgress(@PathParam("domainName") String domainName) {
        return delegate.describeDomainChangeProgress(domainName);
    }

    @GET
    @Path("/es/domain/{domainName}/autoTunes")
    public Response describeDomainAutoTunes(@PathParam("domainName") String domainName) {
        return delegate.describeDomainAutoTunes(domainName);
    }

    @POST
    @Path("/es/domain/{domainName}/config/cancel")
    public Response cancelDomainConfigChange(@PathParam("domainName") String domainName) {
        return delegate.cancelDomainConfigChange(domainName);
    }

    @POST
    @Path("/es/serviceSoftwareUpdate/start")
    public Response startElasticsearchServiceSoftwareUpdate(String body) {
        return delegate.startServiceSoftwareUpdate(body);
    }

    @POST
    @Path("/es/serviceSoftwareUpdate/cancel")
    public Response cancelElasticsearchServiceSoftwareUpdate(String body) {
        return delegate.cancelServiceSoftwareUpdate(body);
    }

    /**
     * Acts on the cloned cluster of a blue/green upgrade in progress. An upgrade finishes at once here, so a
     * domain never has a clone: a valid request about a domain that exists is refused.
     */
    @POST
    @Path("/es/domain/{domainName}/clone")
    public Response updateClone(@Context HttpHeaders headers, @PathParam("domainName") String domainName,
                                String body) {
        ObjectNode request = OpenSearchRequestShapes.read(objectMapper, body);
        request.put("DomainName", domainName);
        OpenSearchRequestShapes.checkLegacy("UpdateClone", request);
        requireOneCloneOption(request);
        service.describeDomain(domainName, regionResolver.resolveRegion(headers));
        throw new AwsException("ResourceNotFoundException",
                "Domain " + domainName + " has no cloned blue/green upgrade in progress.", 409);
    }

    /**
     * The service-linked role is the account's: AWS keeps it while a domain of the account uses a VPC, and
     * deletes it from IAM otherwise.
     */
    @DELETE
    @Path("/es/role")
    public Response deleteElasticsearchServiceRole() {
        service.findVpcDomain().ifPresent(domain -> {
            throw new AwsException("ValidationException", "The service-linked role is in use by the VPC domain "
                    + domain.getDomainName() + ". Delete the VPC domains before the role.", 400);
        });
        ServiceLinkedRoles.roleName(SERVICE_PRINCIPAL).ifPresent(iamService::deleteServiceLinkedRoleIfPresent);
        return Response.ok().build();
    }

    // ── Reserved Instances ───────────────────────────────────────────────────

    @GET
    @Path("/es/reservedInstanceOfferings")
    public Response describeReservedElasticsearchInstanceOfferings(@Context HttpHeaders headers,
                                                                   @Context UriInfo uriInfo,
                                                                   @QueryParam("maxResults") String maxResults,
                                                                   @QueryParam("nextToken") String nextToken) {
        String offeringId = Pagination.rawQueryToken(uriInfo, "offeringId");
        ObjectNode request = describeRequest("DescribeReservedElasticsearchInstanceOfferings",
                "ReservedElasticsearchInstanceOfferingId", offeringId, maxResults, nextToken);
        return Response.ok(OpenSearchPaging.node(objectMapper, "ReservedElasticsearchInstanceOfferings",
                reservedInstances.offerings(offeringId, OpenSearchPaging.maxResults(request), nextToken,
                        regionResolver.resolveRegion(headers)), this::offering)).build();
    }

    @POST
    @Path("/es/purchaseReservedInstanceOffering")
    public Response purchaseReservedElasticsearchInstanceOffering(@Context HttpHeaders headers, String body) {
        ObjectNode request = OpenSearchRequestShapes.read(objectMapper, body);
        OpenSearchRequestShapes.checkLegacy("PurchaseReservedElasticsearchInstanceOffering", request);
        ReservedInstance reservation = reservedInstances.purchase(
                JsonNodes.asText(request.path("ReservedElasticsearchInstanceOfferingId"), null),
                JsonNodes.asText(request.path("ReservationName"), null),
                request.hasNonNull("InstanceCount") ? JsonNodes.asInt(request.get("InstanceCount"), 1) : null,
                regionResolver.resolveRegion(headers));
        return Response.ok(objectMapper.createObjectNode()
                .put("ReservedElasticsearchInstanceId", reservation.id())
                .put("ReservationName", reservation.name())).build();
    }

    @GET
    @Path("/es/reservedInstances")
    public Response describeReservedElasticsearchInstances(@Context HttpHeaders headers,
                                                           @Context UriInfo uriInfo,
                                                           @QueryParam("maxResults") String maxResults,
                                                           @QueryParam("nextToken") String nextToken) {
        String reservationId = Pagination.rawQueryToken(uriInfo, "reservationId");
        ObjectNode request = describeRequest("DescribeReservedElasticsearchInstances",
                "ReservedElasticsearchInstanceId", reservationId, maxResults, nextToken);
        return Response.ok(OpenSearchPaging.node(objectMapper, "ReservedElasticsearchInstances",
                reservedInstances.reservations(reservationId, OpenSearchPaging.maxResults(request), nextToken,
                        regionResolver.resolveRegion(headers)), this::reservation)).build();
    }

    private ObjectNode offering(ReservedInstanceOffering offering) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("ReservedElasticsearchInstanceOfferingId", offering.id());
        node.put("ElasticsearchInstanceType", swapSuffix(offering.instanceType(), SEARCH_SUFFIX, LEGACY_SUFFIX));
        node.put("Duration", offering.duration());
        node.put("FixedPrice", offering.fixedPrice());
        // "A legacy field. For OpenSearch Service, this value is always 0." (Developer Guide)
        node.put("UsagePrice", 0.0);
        node.put("CurrencyCode", ReservedInstanceOffering.CURRENCY);
        node.put("PaymentOption", offering.paymentOption());
        node.putArray("RecurringCharges").addObject().put("RecurringChargeAmount", offering.hourlyCharge())
                .put("RecurringChargeFrequency", "Hourly");
        return node;
    }

    private ObjectNode reservation(ReservedInstance reservation) {
        ObjectNode node = offering(reservation.offering());
        node.put("ReservationName", reservation.name());
        node.put("ReservedElasticsearchInstanceId", reservation.id());
        node.put("StartTime", reservation.startTime() / 1000.0);
        node.put("ElasticsearchInstanceCount", reservation.instanceCount());
        node.put("State", reservedInstances.stateOf(reservation));
        return node;
    }

    /**
     * A describe request, checked. Its ID comes from the raw query, where an empty one stays empty and breaks its
     * pattern: a {@code @QueryParam} reports it as absent, which would list everything.
     */
    private ObjectNode describeRequest(String operation, String idMember, String id, String maxResults,
                                       String nextToken) {
        ObjectNode request = OpenSearchPaging.request(objectMapper, idMember, id, maxResults, nextToken);
        OpenSearchRequestShapes.checkLegacy(operation, request);
        return request;
    }

    // ── Member translation ───────────────────────────────────────────────────

    /**
     * UpdateClone takes exactly one of its three options, and RetentionOptions is a union with a one-hour
     * minimum. The model has none of these, so the request shapes do not check them.
     */
    private static void requireOneCloneOption(ObjectNode request) {
        if (CLONE_OPTIONS.stream().filter(request::hasNonNull).count() != 1) {
            throw SmithyValidationErrors.validationException(
                    "Specify exactly one of TrafficSplitOptions, CutoverOptions or RetentionOptions.");
        }
        JsonNode retention = request.path("RetentionOptions");
        if (retention.isMissingNode() || retention.isNull()) {
            return;
        }
        JsonNode hours = retention.path("RetentionInHours");
        if (retention.hasNonNull("RetentionInHours") == retention.hasNonNull("RetentionAction")) {
            throw SmithyValidationErrors.validationException(
                    "RetentionOptions takes exactly one of RetentionInHours or RetentionAction.");
        }
        if (retention.hasNonNull("RetentionInHours") && JsonNodes.intValue(hours) < 1) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.valueTooSmall(
                    "retentionOptions.retentionInHours", JsonNodes.asText(hours), 1));
        }
    }

    /** A request can name the domain it is about, which then has to exist. */
    private void requireDomain(HttpHeaders headers, String domainName) {
        if (domainName != null && !domainName.isBlank()) {
            service.describeDomain(domainName, regionResolver.resolveRegion(headers));
        }
    }

    /** A page of {@code values}; {@code listing} names what is listed, and a token of another one is refused. */
    private Response page(String member, List<String> values, String listing, String maxResults, String nextToken) {
        PaginatedResult<Integer> page = Pagination.paginate(IntStream.range(0, values.size()).boxed().toList(),
                "%04d"::formatted, Pagination.parseMaxResults(maxResults, "ValidationException"), nextToken,
                MAX_PAGE, MAX_PAGE, MAX_TOKEN_LENGTH, "ValidationException", listing);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray(member);
        page.items().forEach(index -> array.add(values.get(index)));
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private ObjectNode readObject(String body) {
        try {
            if (body != null && objectMapper.readTree(body) instanceof ObjectNode request) {
                return request;
            }
        } catch (JacksonException e) {
            throw new AwsException("ValidationException", e.getMessage(), 400);
        }
        throw new AwsException("ValidationException", "The request body must be a JSON object.", 400);
    }

    /** The legacy model has no {@code EgressEnabled}, so a request that carries it leaves the default. */
    private String withoutEgress(String body) {
        ObjectNode request = readObject(body);
        dropEgress(request);
        return request.toString();
    }

    /** The legacy model authorizes accounts only, and AWS ignores members a model does not have. */
    private String withoutService(String body) {
        return readObject(body).without(List.of("Service", "ServiceOptions")).toString();
    }

    private static Response toLegacyVpcEndpoint(Response response) {
        ObjectNode body = (ObjectNode) response.getEntity();
        dropEgress(body.path("VpcEndpoint"));
        body.path("VpcEndpoints").forEach(ElasticsearchController::dropEgress);
        return response;
    }

    private static void dropEgress(JsonNode holder) {
        if (holder.path("VpcOptions") instanceof ObjectNode options) {
            options.remove("EgressEnabled");
        }
    }

    private String toOpenSearch(String body, boolean create) {
        JsonNode tree;
        try {
            tree = objectMapper.readTree(body);
        } catch (JacksonException e) {
            throw new AwsException("ValidationException", e.getMessage(), 400);
        }
        if (!(tree instanceof ObjectNode req)) {
            return body;
        }
        rename(req, "ElasticsearchClusterConfig", "ClusterConfig");
        swapInstanceTypeSuffix(req.path("ClusterConfig"), LEGACY_SUFFIX, SEARCH_SUFFIX);
        JsonNode version = req.remove("ElasticsearchVersion");
        if (version != null && !version.isNull()) {
            // ElasticsearchVersionString is a pattern no blank or non-string value matches.
            if (!version.isString() || JsonNodes.asText(version).isBlank()) {
                throw new AwsException("ValidationException",
                        "ElasticsearchVersion must be a version string such as 7.10.", 400);
            }
            req.put("EngineVersion", toEngineVersion(JsonNodes.asText(version)));
        } else if (create) {
            req.put("EngineVersion", DEFAULT_VERSION);
        }
        return req.toString();
    }

    private static Response toLegacy(Response response) {
        if (!(response.getEntity() instanceof ObjectNode body)) {
            return response;
        }
        if (body.get("DomainStatus") instanceof ObjectNode status) {
            toLegacyStatus(status);
        }
        body.path("DomainStatusList").forEach(s -> toLegacyStatus((ObjectNode) s));
        if (body.get("DomainConfig") instanceof ObjectNode config) {
            rename(config, "ClusterConfig", "ElasticsearchClusterConfig");
            swapInstanceTypeSuffix(config.path("ElasticsearchClusterConfig").path("Options"),
                    SEARCH_SUFFIX, LEGACY_SUFFIX);
            if (config.remove("EngineVersion") instanceof ObjectNode version) {
                version.put("Options", toLegacyVersion(JsonNodes.asText(version.path("Options"), null)));
                config.set("ElasticsearchVersion", version);
            }
        }
        return response;
    }

    private static void toLegacyStatus(ObjectNode status) {
        rename(status, "ClusterConfig", "ElasticsearchClusterConfig");
        swapInstanceTypeSuffix(status.path("ElasticsearchClusterConfig"), SEARCH_SUFFIX, LEGACY_SUFFIX);
        JsonNode version = status.remove("EngineVersion");
        if (version != null) {
            status.put("ElasticsearchVersion", toLegacyVersion(JsonNodes.asText(version, null)));
        }
    }

    /**
     * ESPartitionInstanceType lists only {@code *.elasticsearch} types while the store
     * (and the 2021 API) uses {@code *.search}, so instance types are respelled on the
     * way in and out.
     */
    private static void swapInstanceTypeSuffix(JsonNode cluster, String from, String to) {
        // The store keeps no WarmType to respell.
        for (String member : List.of("InstanceType", "DedicatedMasterType")) {
            String type = JsonNodes.asText(cluster.path(member), "");
            if (cluster instanceof ObjectNode node && type.endsWith(from)) {
                node.put(member, swapSuffix(type, from, to));
            }
        }
    }

    private static String swapSuffix(String type, String from, String to) {
        return type.endsWith(from) ? type.substring(0, type.length() - from.length()) + to : type;
    }

    private static void rename(ObjectNode node, String from, String to) {
        JsonNode value = node.remove(from);
        if (value != null) {
            node.set(to, value);
        }
    }

    static String toEngineVersion(String legacy) {
        if (legacy == null || legacy.isBlank()
                || legacy.startsWith(ES_PREFIX) || legacy.startsWith(OS_PREFIX)) {
            return legacy;
        }
        // ElasticsearchVersionString also accepts the short OS_X.Y spelling of OpenSearch_X.Y.
        if (legacy.startsWith("OS_")) {
            return OS_PREFIX + legacy.substring("OS_".length());
        }
        return ES_PREFIX + legacy;
    }

    static String toLegacyVersion(String engineVersion) {
        return engineVersion != null && engineVersion.startsWith(ES_PREFIX)
                ? engineVersion.substring(ES_PREFIX.length())
                : engineVersion;
    }
}
