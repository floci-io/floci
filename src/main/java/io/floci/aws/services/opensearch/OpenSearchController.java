package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.opensearch.model.AdvancedSecurityOptions;
import io.floci.aws.services.opensearch.model.AuthorizedPrincipal;
import io.floci.aws.services.opensearch.model.ClusterConfig;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.services.opensearch.model.DomainEndpointOptions;
import io.floci.aws.services.opensearch.model.EbsOptions;
import io.floci.aws.services.opensearch.model.EncryptionAtRestOptions;
import io.floci.aws.services.opensearch.model.NodeToNodeEncryptionOptions;
import io.floci.aws.services.opensearch.model.OffPeakWindowOptions;
import io.floci.aws.services.opensearch.model.OpenSearchVpcEndpoint;
import io.floci.aws.services.opensearch.model.SoftwareUpdateOptions;
import io.floci.aws.services.opensearch.model.VpcOptions;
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
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

@Path("/2021-01-01")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class OpenSearchController {

    private static final Logger LOG = Logger.getLogger(OpenSearchController.class);
    private static final int TAG_KEY_MAX_LENGTH = 128;
    private static final int TAG_VALUE_MAX_LENGTH = 256;

    private final OpenSearchService service;
    private final OpenSearchVpcEndpointService vpcEndpoints;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public OpenSearchController(OpenSearchService service, OpenSearchVpcEndpointService vpcEndpoints,
                                RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.service = service;
        this.vpcEndpoints = vpcEndpoints;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/opensearch/domain")
    public Response createDomain(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode req = objectMapper.readTree(body);
            String domainName = JsonNodes.asText(req.path("DomainName"), null);
            String engineVersion = JsonNodes.asText(req.path("EngineVersion"), null);
            String accessPolicies = JsonNodes.asText(req.path("AccessPolicies"), null);
            ClusterConfig clusterConfig = parseClusterConfig(req.path("ClusterConfig"));
            EbsOptions ebsOptions = parseEbsOptions(req.path("EBSOptions"));
            Map<String, String> tags = parseTags(req.path("TagList"));

            OpenSearchService.DomainOptions options = new OpenSearchService.DomainOptions(
                    parseVpcOptions(req.path("VPCOptions")),
                    parseAdvancedSecurityOptions(req.path("AdvancedSecurityOptions")),
                    parseEncryptionAtRestOptions(req.path("EncryptionAtRestOptions")),
                    parseNodeToNodeEncryptionOptions(req.path("NodeToNodeEncryptionOptions")),
                    parseDomainEndpointOptions(req.path("DomainEndpointOptions"), null),
                    parseAdvancedOptions(req.path("AdvancedOptions")),
                    JsonNodes.asText(req.path("IPAddressType"), null),
                    parseOffPeakWindowOptions(req.path("OffPeakWindowOptions")),
                    parseSoftwareUpdateOptions(req.path("SoftwareUpdateOptions")));

            Domain domain = service.createDomain(domainName, engineVersion, clusterConfig,
                    ebsOptions, tags, accessPolicies, options, region);

            ObjectNode response = objectMapper.createObjectNode();
            response.set("DomainStatus", toDomainStatusNode(domain));
            return Response.ok(response).build();
        } catch (AwsException e) {
            throw e;
        } catch (JacksonException e) {
            throw new AwsException("ValidationException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/opensearch/domain/{domainName}")
    public Response describeDomain(@Context HttpHeaders headers,
                                    @PathParam("domainName") String domainName) {
        Domain domain = service.describeDomain(domainName, regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("DomainStatus", toDomainStatusNode(domain));
        return Response.ok(response).build();
    }

    @POST
    @Path("/opensearch/domain-info")
    public Response describeDomains(@Context HttpHeaders headers, String body) {
        try {
            JsonNode req = objectMapper.readTree(body);
            List<String> names = new ArrayList<>();
            req.path("DomainNames").forEach(n -> names.add(JsonNodes.asText(n)));
            List<Domain> domains = service.describeDomains(names, regionResolver.resolveRegion(headers));

            ObjectNode response = objectMapper.createObjectNode();
            ArrayNode list = response.putArray("DomainStatusList");
            domains.forEach(d -> list.add(toDomainStatusNode(d)));
            return Response.ok(response).build();
        } catch (AwsException e) {
            throw e;
        } catch (JacksonException e) {
            throw new AwsException("ValidationException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/domain")
    public Response listDomainNames(@Context HttpHeaders headers,
                                     @QueryParam("engineType") String engineType) {
        List<Domain> domains = service.listDomainNames(engineType, regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode list = response.putArray("DomainNames");
        for (Domain d : domains) {
            ObjectNode entry = objectMapper.createObjectNode();
            entry.put("DomainName", d.getDomainName());
            String ev = d.getEngineVersion();
            entry.put("EngineType", (ev != null && ev.startsWith("Elasticsearch")) ? "Elasticsearch" : "OpenSearch");
            list.add(entry);
        }
        return Response.ok(response).build();
    }

    @GET
    @Path("/opensearch/domain/{domainName}/config")
    public Response describeDomainConfig(@Context HttpHeaders headers,
                                          @PathParam("domainName") String domainName) {
        Domain domain = service.describeDomain(domainName, regionResolver.resolveRegion(headers));
        long epochSeconds = domain.getCreatedAt() != null ? domain.getCreatedAt().getEpochSecond() : 0;

        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode domainConfig = response.putObject("DomainConfig");

        ObjectNode clusterSection = domainConfig.putObject("ClusterConfig");
        clusterSection.set("Options", toClusterConfigNode(domain.getClusterConfig()));
        clusterSection.set("Status", configStatusNode(epochSeconds));

        ObjectNode ebsSection = domainConfig.putObject("EBSOptions");
        ebsSection.set("Options", toEbsOptionsNode(domain.getEbsOptions()));
        ebsSection.set("Status", configStatusNode(epochSeconds));

        ObjectNode versionSection = domainConfig.putObject("EngineVersion");
        versionSection.put("Options", domain.getEngineVersion());
        versionSection.set("Status", configStatusNode(epochSeconds));

        attachDomainOptionConfigs(domainConfig, domain, epochSeconds);

        return Response.ok(response).build();
    }

    @POST
    @Path("/opensearch/domain/{domainName}/config")
    public Response updateDomainConfig(@Context HttpHeaders headers,
                                        @PathParam("domainName") String domainName,
                                        String body) {
        try {
            JsonNode req = objectMapper.readTree(body);
            boolean dryRun = dryRun(req);
            String engineVersion = JsonNodes.asText(req.path("EngineVersion"), null);
            String accessPolicies = JsonNodes.asText(req.path("AccessPolicies"), null);
            ClusterConfig clusterConfig = parseClusterConfig(req.path("ClusterConfig"));
            EbsOptions ebsOptions = parseEbsOptions(req.path("EBSOptions"));

            OpenSearchService.DomainOptions options = new OpenSearchService.DomainOptions(
                    parseVpcOptions(req.path("VPCOptions")),
                    parseAdvancedSecurityOptions(req.path("AdvancedSecurityOptions")),
                    parseEncryptionAtRestOptions(req.path("EncryptionAtRestOptions")),
                    parseNodeToNodeEncryptionOptions(req.path("NodeToNodeEncryptionOptions")),
                    parseDomainEndpointOptions(req.path("DomainEndpointOptions"),
                            service.findDomain(domainName, regionResolver.resolveRegion(headers))
                                    .map(Domain::getDomainEndpointOptions).orElse(null)),
                    parseAdvancedOptions(req.path("AdvancedOptions")),
                    JsonNodes.asText(req.path("IPAddressType"), null),
                    parseOffPeakWindowOptions(req.path("OffPeakWindowOptions")),
                    parseSoftwareUpdateOptions(req.path("SoftwareUpdateOptions")));

            Domain domain = service.updateDomainConfig(domainName, engineVersion, clusterConfig,
                    ebsOptions, accessPolicies, options, regionResolver.resolveRegion(headers), dryRun);
            String deploymentType = dryRun ? OpenSearchDeploymentTypes.of(objectMapper, domain, engineVersion,
                    clusterConfig, ebsOptions, accessPolicies, options) : null;

            long epochSeconds = domain.getCreatedAt() != null ? domain.getCreatedAt().getEpochSecond() : 0;
            ObjectNode response = objectMapper.createObjectNode();
            ObjectNode domainConfig = response.putObject("DomainConfig");

            ObjectNode clusterSection = domainConfig.putObject("ClusterConfig");
            clusterSection.set("Options", toClusterConfigNode(domain.getClusterConfig()));
            clusterSection.set("Status", configStatusNode(epochSeconds));

            ObjectNode ebsSection = domainConfig.putObject("EBSOptions");
            ebsSection.set("Options", toEbsOptionsNode(domain.getEbsOptions()));
            ebsSection.set("Status", configStatusNode(epochSeconds));

            ObjectNode versionSection = domainConfig.putObject("EngineVersion");
            versionSection.put("Options", domain.getEngineVersion());
            versionSection.set("Status", configStatusNode(epochSeconds));

            attachDomainOptionConfigs(domainConfig, domain, epochSeconds);
            if (dryRun) {
                // The domain's configuration as it is, and the deployment the change would take on AWS.
                ObjectNode results = response.putObject("DryRunResults").put("DeploymentType", deploymentType);
                if (OpenSearchDeploymentTypes.BLUE_GREEN.equals(deploymentType)) {
                    results.put("Message", OpenSearchDeploymentTypes.BLUE_GREEN_MESSAGE);
                }
            }

            return Response.ok(response).build();
        } catch (AwsException e) {
            throw e;
        } catch (JacksonException e) {
            throw new AwsException("ValidationException", e.getMessage(), 400);
        }
    }

    /**
     * {@code DryRun} and {@code DryRunMode}, read before the domain is looked up: AWS refuses a {@code DryRun} that
     * isn't a boolean (it reads the strings "true" and "false" as booleans), a {@code DryRunMode} that isn't a string,
     * or an unknown one, ahead of an unknown domain (measured in us-east-1).
     */
    private static boolean dryRun(JsonNode req) {
        JsonNode mode = req.path("DryRunMode");
        if (!mode.isMissingNode() && !mode.isNull()) {
            if (!mode.isString()) {
                throw new AwsException("SerializationException", notAString(mode), 400);
            }
            String value = JsonNodes.asText(mode, null);
            if (!"Basic".equals(value) && !"Verbose".equals(value)) {
                throw SmithyValidationErrors.validationException("Value '" + value + "' at 'dryRunMode' failed to "
                        + "satisfy constraint: Member must satisfy enum value set: [Verbose, Basic]");
            }
        }
        JsonNode dryRun = req.path("DryRun");
        if (dryRun.isMissingNode() || dryRun.isNull()) {
            return false;
        }
        if (dryRun.isBoolean()) {
            return dryRun.booleanValue();
        }
        String text = dryRun.isString() ? JsonNodes.asText(dryRun, null) : null;
        if ("true".equals(text) || "false".equals(text)) {
            return Boolean.parseBoolean(text);
        }
        throw new AwsException("SerializationException", dryRun.isNumber()
                ? "NUMBER_VALUE cannot be converted to Boolean" : "Unexpected token received from parser", 400);
    }

    /** AWS's message for a JSON value given where a string member belongs; an array gets none. */
    private static String notAString(JsonNode value) {
        if (value.isObject()) {
            return "Start of structure or map found where not expected";
        }
        if (value.isNumber()) {
            return "NUMBER_VALUE cannot be converted to String";
        }
        if (value.isBoolean()) {
            return (value.booleanValue() ? "TRUE_VALUE" : "FALSE_VALUE") + " cannot be converted to String";
        }
        return null;
    }

    @DELETE
    @Path("/opensearch/domain/{domainName}")
    public Response deleteDomain(@Context HttpHeaders headers,
                                  @PathParam("domainName") String domainName) {
        Domain domain = service.deleteDomain(domainName, regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("DomainStatus", toDomainStatusNode(domain));
        return Response.ok(response).build();
    }

    // ── Tags ─────────────────────────────────────────────────────────────────

    @POST
    @Path("/tags")
    public Response addTags(@Context HttpHeaders headers, String body) {
        try {
            JsonNode req = objectMapper.readTree(body);
            String arn = JsonNodes.asText(req.path("ARN"), null);
            if (arn == null || arn.isBlank()) {
                throw new AwsException("ValidationException", "ARN is required.", 400);
            }
            Map<String, String> tags = parseTags(req.path("TagList"));
            service.addTags(arn, tags);
            return Response.ok("{}").build();
        } catch (AwsException e) {
            throw e;
        } catch (JacksonException e) {
            throw new AwsException("ValidationException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/tags/")
    public Response listTags(@Context HttpHeaders headers, @QueryParam("arn") String arn) {
        if (arn == null || arn.isBlank()) {
            throw new AwsException("ValidationException", "ARN query parameter is required.", 400);
        }
        Map<String, String> tags = service.listTags(arn);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode tagList = response.putArray("TagList");
        tags.forEach((k, v) -> {
            ObjectNode tag = objectMapper.createObjectNode();
            tag.put("Key", k);
            tag.put("Value", v);
            tagList.add(tag);
        });
        return Response.ok(response).build();
    }

    @POST
    @Path("/tags-removal")
    public Response removeTags(@Context HttpHeaders headers, String body) {
        try {
            JsonNode req = objectMapper.readTree(body);
            String arn = JsonNodes.asText(req.path("ARN"), null);
            if (arn == null || arn.isBlank()) {
                throw new AwsException("ValidationException", "ARN is required.", 400);
            }
            List<String> tagKeys = new ArrayList<>();
            req.path("TagKeys").forEach(n -> tagKeys.add(JsonNodes.asText(n)));
            service.removeTags(arn, tagKeys);
            return Response.ok("{}").build();
        } catch (AwsException e) {
            throw e;
        } catch (JacksonException e) {
            throw new AwsException("ValidationException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/opensearch/versions")
    public Response listVersions(@Context HttpHeaders headers) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode versions = response.putArray("Versions");
        OpenSearchVersions.supportedVersions().forEach(versions::add);
        return Response.ok(response).build();
    }

    @GET
    @Path("/opensearch/compatibleVersions")
    public Response getCompatibleVersions(@Context HttpHeaders headers,
                                           @QueryParam("domainName") String domainName) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode compatibleVersions = response.putArray("CompatibleVersions");

        // When domainName is set, narrow the response to that domain's source
        // version — matches AWS's GetCompatibleVersions behavior. Otherwise
        // return the full matrix so SDK clients can render upgrade pickers.
        if (domainName != null && !domainName.isBlank()) {
            String sourceVersion = service
                    .describeDomain(domainName, regionResolver.resolveRegion(headers))
                    .getEngineVersion();
            ObjectNode entry = objectMapper.createObjectNode();
            entry.put("SourceVersion", sourceVersion);
            ArrayNode targets = entry.putArray("TargetVersions");
            OpenSearchVersions.compatibleTargets(sourceVersion).forEach(targets::add);
            compatibleVersions.add(entry);
        } else {
            OpenSearchVersions.compatibilityMatrix().forEach((source, targetList) -> {
                ObjectNode entry = objectMapper.createObjectNode();
                entry.put("SourceVersion", source);
                ArrayNode targets = entry.putArray("TargetVersions");
                targetList.forEach(targets::add);
                compatibleVersions.add(entry);
            });
        }

        return Response.ok(response).build();
    }

    @GET
    @Path("/opensearch/instanceTypeDetails/{engineVersion}")
    public Response listInstanceTypeDetails(@Context HttpHeaders headers,
                                             @PathParam("engineVersion") String engineVersion) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode details = response.putArray("InstanceTypeDetails");
        for (String instanceType : OpenSearchInstanceTypes.listFor(engineVersion)) {
            OpenSearchInstanceTypes.InstanceTypeSpec spec = OpenSearchInstanceTypes.specOf(instanceType);
            ObjectNode detail = objectMapper.createObjectNode();
            detail.put("InstanceType", spec.instanceType());
            detail.put("EncryptionEnabled", spec.encryptionEnabled());
            detail.put("CognitoEnabled", spec.cognitoEnabled());
            detail.put("AppLogsEnabled", spec.appLogsEnabled());
            detail.put("AdvancedSecurityEnabled", spec.advancedSecurityEnabled());
            ArrayNode roles = detail.putArray("InstanceRole");
            OpenSearchInstanceTypes.DATA_ROLE.forEach(roles::add);
            details.add(detail);
        }
        return Response.ok(response).build();
    }

    @GET
    @Path("/opensearch/instanceTypeLimits/{engineVersion}/{instanceType}")
    public Response describeInstanceTypeLimits(@Context HttpHeaders headers,
                                                @PathParam("engineVersion") String engineVersion,
                                                @PathParam("instanceType") String instanceType) {
        OpenSearchInstanceTypes.requireSupported(instanceType, engineVersion);
        OpenSearchInstanceTypes.InstanceTypeSpec spec = OpenSearchInstanceTypes.specOf(instanceType);
        if (spec == null) {
            // Generic fallback so freshly announced types don't 404 here.
            spec = OpenSearchInstanceTypes.genericFallback(instanceType);
        }

        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode limitsByRole = response.putObject("LimitsByRole");
        ObjectNode dataRole = limitsByRole.putObject("data");

        ArrayNode storageTypes = dataRole.putArray("StorageTypes");
        ObjectNode storageType = objectMapper.createObjectNode();
        storageType.put("StorageTypeName", spec.storageType());
        storageType.put("StorageSubTypeName", spec.ebsAttachable() ? "standard" : "managed");
        ArrayNode storageTypeLimits = storageType.putArray("StorageTypeLimits");
        ObjectNode minLimit = objectMapper.createObjectNode();
        minLimit.put("LimitName", "MinimumVolumeSize");
        minLimit.putArray("LimitValues").add(String.valueOf(spec.minVolumeSizeGib()));
        storageTypeLimits.add(minLimit);
        ObjectNode maxLimit = objectMapper.createObjectNode();
        maxLimit.put("LimitName", "MaximumVolumeSize");
        maxLimit.putArray("LimitValues").add(String.valueOf(spec.maxVolumeSizeGib()));
        storageTypeLimits.add(maxLimit);
        storageTypes.add(storageType);

        ObjectNode instanceLimits = dataRole.putObject("InstanceLimits");
        ObjectNode instanceCountLimits = instanceLimits.putObject("InstanceCountLimits");
        instanceCountLimits.put("MinimumInstanceCount", spec.minInstanceCount());
        instanceCountLimits.put("MaximumInstanceCount", spec.maxInstanceCount());

        dataRole.putArray("AdditionalLimits");

        return Response.ok(response).build();
    }

    @GET
    @Path("/opensearch/domain/{domainName}/progress")
    public Response describeDomainChangeProgress(@PathParam("domainName") String domainName) {
        ObjectNode response = objectMapper.createObjectNode();
        response.putObject("ChangeProgressStatus");
        return Response.ok(response).build();
    }

    @GET
    @Path("/opensearch/domain/{domainName}/autoTunes")
    public Response describeDomainAutoTunes(@PathParam("domainName") String domainName) {
        ObjectNode response = objectMapper.createObjectNode();
        response.putArray("AutoTunes");
        return Response.ok(response).build();
    }

    @GET
    @Path("/opensearch/domain/{domainName}/dryRun")
    public Response describeDryRunProgress(@PathParam("domainName") String domainName) {
        ObjectNode response = objectMapper.createObjectNode();
        response.putObject("DryRunProgressStatus");
        return Response.ok(response).build();
    }

    @GET
    @Path("/opensearch/domain/{domainName}/health")
    public Response describeDomainHealth(@PathParam("domainName") String domainName) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ClusterHealth", "Green");
        return Response.ok(response).build();
    }

    @GET
    @Path("/opensearch/upgradeDomain/{domainName}/history")
    public Response getUpgradeHistory(@PathParam("domainName") String domainName) {
        ObjectNode response = objectMapper.createObjectNode();
        response.putArray("UpgradeHistories");
        return Response.ok(response).build();
    }

    @GET
    @Path("/opensearch/upgradeDomain/{domainName}/status")
    public Response getUpgradeStatus(@PathParam("domainName") String domainName) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("UpgradeStep", "UPGRADE");
        response.put("StepStatus", "SUCCEEDED");
        response.put("UpgradeName", "");
        return Response.ok(response).build();
    }

    @POST
    @Path("/opensearch/upgradeDomain")
    public Response upgradeDomain(@Context HttpHeaders headers, String body) {
        try {
            JsonNode req = objectMapper.readTree(body);
            String domainName = JsonNodes.asText(req.path("DomainName"), null);
            String targetVersion = JsonNodes.asText(req.path("TargetVersion"), null);
            boolean checkOnly = JsonNodes.asBoolean(req.path("PerformCheckOnly"), false);
            String region = regionResolver.resolveRegion(headers);
            Domain domain = checkOnly
                    ? service.requireUpgradable(domainName, targetVersion, region)
                    : service.upgradeDomain(domainName, targetVersion, region);

            ObjectNode response = objectMapper.createObjectNode();
            response.put("UpgradeId", UUID.randomUUID().toString());
            response.put("DomainName", domain.getDomainName());
            response.put("TargetVersion", targetVersion);
            response.put("PerformCheckOnly", checkOnly);
            return Response.ok(response).build();
        } catch (AwsException e) {
            throw e;
        } catch (JacksonException e) {
            throw new AwsException("ValidationException", e.getMessage(), 400);
        }
    }

    @POST
    @Path("/opensearch/domain/{domainName}/config/cancel")
    public Response cancelDomainConfigChange(@PathParam("domainName") String domainName) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("DryRun", false);
        response.putArray("CancelledChangeIds");
        return Response.ok(response).build();
    }

    @POST
    @Path("/opensearch/serviceSoftwareUpdate/start")
    public Response startServiceSoftwareUpdate(String body) {
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode options = response.putObject("ServiceSoftwareOptions");
        options.put("UpdateAvailable", false);
        options.put("Cancellable", false);
        options.put("UpdateStatus", "COMPLETED");
        options.put("Description", "There is no software update available for this domain.");
        options.put("AutomatedUpdateDate", 0);
        options.put("OptionalDeployment", false);
        return Response.ok(response).build();
    }

    @POST
    @Path("/opensearch/serviceSoftwareUpdate/cancel")
    public Response cancelServiceSoftwareUpdate(String body) {
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode options = response.putObject("ServiceSoftwareOptions");
        options.put("UpdateAvailable", false);
        options.put("Cancellable", false);
        options.put("UpdateStatus", "COMPLETED");
        options.put("Description", "There is no software update available for this domain.");
        options.put("AutomatedUpdateDate", 0);
        options.put("OptionalDeployment", false);
        return Response.ok(response).build();
    }

    // ── VPC endpoints ────────────────────────────────────────────────────────

    @POST
    @Path("/opensearch/vpcEndpoints")
    public Response createVpcEndpoint(@Context HttpHeaders headers, String body) {
        JsonNode req = readBody(body);
        OpenSearchVpcEndpoint endpoint = vpcEndpoints.create(JsonNodes.asText(req.path("DomainArn"), null),
                parseVpcOptions(req.path("VpcOptions")), egressEnabled(req), JsonNodes.asText(req.path("ClientToken"), null),
                regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("VpcEndpoint", toVpcEndpointNode(endpoint, "CREATING"));
        return Response.ok(response).build();
    }

    @POST
    @Path("/opensearch/vpcEndpoints/describe")
    public Response describeVpcEndpoints(@Context HttpHeaders headers, String body) {
        JsonNode req = readBody(body);
        List<String> ids = null;
        if (req.path("VpcEndpointIds").isArray()) {
            ids = new ArrayList<>();
            for (JsonNode id : req.path("VpcEndpointIds")) {
                ids.add(JsonNodes.asText(id));
            }
        }
        OpenSearchVpcEndpointService.DescribeResult result =
                vpcEndpoints.describe(ids, regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode found = response.putArray("VpcEndpoints");
        result.endpoints().forEach(endpoint -> found.add(toVpcEndpointNode(endpoint, endpoint.getStatus())));
        ArrayNode errors = response.putArray("VpcEndpointErrors");
        for (OpenSearchVpcEndpointService.EndpointError error : result.errors()) {
            errors.addObject()
                    .put("VpcEndpointId", error.vpcEndpointId())
                    .put("ErrorCode", error.errorCode())
                    .put("ErrorMessage", error.errorMessage());
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/opensearch/vpcEndpoints/update")
    public Response updateVpcEndpoint(@Context HttpHeaders headers, String body) {
        JsonNode req = readBody(body);
        OpenSearchVpcEndpoint endpoint = vpcEndpoints.update(JsonNodes.asText(req.path("VpcEndpointId"), null),
                parseVpcOptions(req.path("VpcOptions")), egressEnabled(req), regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("VpcEndpoint", toVpcEndpointNode(endpoint, "UPDATING"));
        return Response.ok(response).build();
    }

    @DELETE
    @Path("/opensearch/vpcEndpoints/{vpcEndpointId}")
    public Response deleteVpcEndpoint(@Context HttpHeaders headers,
                                      @PathParam("vpcEndpointId") String vpcEndpointId) {
        OpenSearchVpcEndpoint endpoint = vpcEndpoints.delete(vpcEndpointId, regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("VpcEndpointSummary", toVpcEndpointSummaryNode(endpoint, "DELETING"));
        return Response.ok(response).build();
    }

    /** One page holds every endpoint, so no {@code NextToken} is returned. */
    @GET
    @Path("/opensearch/vpcEndpoints")
    public Response listVpcEndpoints(@Context HttpHeaders headers) {
        return vpcEndpointSummaries(vpcEndpoints.list(regionResolver.resolveRegion(headers)));
    }

    @GET
    @Path("/opensearch/domain/{domainName}/vpcEndpoints")
    public Response listVpcEndpointsForDomain(@Context HttpHeaders headers,
                                              @PathParam("domainName") String domainName) {
        return vpcEndpointSummaries(vpcEndpoints.listForDomain(domainName, regionResolver.resolveRegion(headers)));
    }

    @POST
    @Path("/opensearch/domain/{domainName}/authorizeVpcEndpointAccess")
    public Response authorizeVpcEndpointAccess(@Context HttpHeaders headers,
                                               @PathParam("domainName") String domainName, String body) {
        AuthorizedPrincipal principal = vpcEndpoints.authorize(domainName, readBody(body),
                regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("AuthorizedPrincipal", toAuthorizedPrincipalNode(principal));
        return Response.ok(response).build();
    }

    @POST
    @Path("/opensearch/domain/{domainName}/revokeVpcEndpointAccess")
    public Response revokeVpcEndpointAccess(@Context HttpHeaders headers,
                                            @PathParam("domainName") String domainName, String body) {
        vpcEndpoints.revoke(domainName, readBody(body), regionResolver.resolveRegion(headers));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    /** A domain has at most ten principals, so one page holds them all. */
    @GET
    @Path("/opensearch/domain/{domainName}/listVpcEndpointAccess")
    public Response listVpcEndpointAccess(@Context HttpHeaders headers, @PathParam("domainName") String domainName) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode list = response.putArray("AuthorizedPrincipalList");
        vpcEndpoints.authorizedPrincipals(domainName, regionResolver.resolveRegion(headers))
                .forEach(principal -> list.add(toAuthorizedPrincipalNode(principal)));
        response.putNull("NextToken");
        return Response.ok(response).build();
    }

    private ObjectNode toAuthorizedPrincipalNode(AuthorizedPrincipal principal) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("PrincipalType", principal.type());
        node.put("Principal", principal.principal());
        if (principal.supportedRegions() != null) {
            ArrayNode regions = node.putObject("ServiceOptions").putArray("SupportedRegions");
            principal.supportedRegions().forEach(regions::add);
        }
        return node;
    }

    private Response vpcEndpointSummaries(List<OpenSearchVpcEndpoint> endpoints) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode list = response.putArray("VpcEndpointSummaryList");
        endpoints.forEach(endpoint -> list.add(toVpcEndpointSummaryNode(endpoint, endpoint.getStatus())));
        return Response.ok(response).build();
    }

    private ObjectNode toVpcEndpointNode(OpenSearchVpcEndpoint endpoint, String status) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("VpcEndpointId", endpoint.getVpcEndpointId());
        node.put("VpcEndpointOwner", endpoint.getVpcEndpointOwner());
        node.put("DomainArn", endpoint.getDomainArn());
        ObjectNode options = toVpcOptionsNode(endpoint.getVpcOptions());
        if (endpoint.getEgressEnabled() != null) {
            options.put("EgressEnabled", endpoint.getEgressEnabled());
        }
        node.set("VpcOptions", options);
        node.put("Status", status);
        vpcEndpoints.endpointAddress(endpoint).ifPresent(address -> node.put("Endpoint", address));
        return node;
    }

    private ObjectNode toVpcEndpointSummaryNode(OpenSearchVpcEndpoint endpoint, String status) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("VpcEndpointId", endpoint.getVpcEndpointId());
        node.put("VpcEndpointOwner", endpoint.getVpcEndpointOwner());
        node.put("DomainArn", endpoint.getDomainArn());
        node.put("Status", status);
        return node;
    }

    private static Boolean egressEnabled(JsonNode req) {
        JsonNode egress = req.path("VpcOptions").path("EgressEnabled");
        return egress.isBoolean() ? JsonNodes.asBoolean(egress, false) : null;
    }

    private JsonNode readBody(String body) {
        try {
            return body == null || body.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
        } catch (JacksonException e) {
            throw new AwsException("ValidationException", e.getMessage(), 400);
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    ObjectNode toDomainStatusNode(Domain domain) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("ARN", domain.getArn());
        node.put("DomainId", domain.getDomainId());
        node.put("DomainName", domain.getDomainName());
        node.put("EngineVersion", domain.getEngineVersion());
        node.put("Created", !domain.isProcessing());
        node.put("Processing", domain.isProcessing());
        node.put("Deleted", domain.isDeleted());
        // The Terraform AWS provider's create waiter polls this, not Processing.
        node.put("DomainProcessingStatus",
                domain.isDeleted() ? "Deleting" : domain.isProcessing() ? "Creating" : "Active");
        String clientEndpoint = service.clientEndpoint(domain);
        String endpoint = clientEndpoint != null ? clientEndpoint.replaceFirst("(?i)^https?://", "") : "";
        if (domain.getVpcOptions() == null) {
            node.put("Endpoint", endpoint);
        } else if (!endpoint.isEmpty()) {
            // AWS reports a domain in a VPC under Endpoints.vpc and leaves Endpoint out; the Terraform
            // AWS provider refuses a VPC domain that carries an Endpoint.
            node.putObject("Endpoints").put("vpc", endpoint);
        }
        if (domain.getAccessPolicies() != null) {
            node.put("AccessPolicies", service.accessPoliciesAsKept(domain));
        }
        node.set("ClusterConfig", toClusterConfigNode(domain.getClusterConfig()));
        node.set("EBSOptions", toEbsOptionsNode(domain.getEbsOptions()));
        node.putObject("CognitoOptions").put("Enabled", false);
        if (domain.getVpcOptions() != null) {
            node.set("VPCOptions", toVpcOptionsNode(domain.getVpcOptions()));
        }
        if (domain.getAdvancedSecurityOptions() != null) {
            node.set("AdvancedSecurityOptions", toAdvancedSecurityNode(domain.getAdvancedSecurityOptions()));
        }
        if (domain.getEncryptionAtRestOptions() != null) {
            node.set("EncryptionAtRestOptions", toEncryptionAtRestNode(domain.getEncryptionAtRestOptions()));
        }
        if (domain.getNodeToNodeEncryptionOptions() != null) {
            node.set("NodeToNodeEncryptionOptions", toNodeToNodeEncryptionNode(domain.getNodeToNodeEncryptionOptions()));
        }
        if (domain.getDomainEndpointOptions() != null) {
            node.set("DomainEndpointOptions", toDomainEndpointOptionsNode(domain.getDomainEndpointOptions()));
        }
        node.set("AdvancedOptions", toAdvancedOptionsNode(domain));
        node.put("IPAddressType", ipAddressTypeOf(domain));
        if (domain.getOffPeakWindowOptions() != null) {
            node.set("OffPeakWindowOptions", toOffPeakWindowNode(domain.getOffPeakWindowOptions()));
        }
        if (domain.getSoftwareUpdateOptions() != null) {
            node.set("SoftwareUpdateOptions", toSoftwareUpdateNode(domain.getSoftwareUpdateOptions()));
        }
        return node;
    }

    /**
     * Attach optional config sections to {@code DescribeDomainConfig} /
     * {@code UpdateDomainConfig} responses. Only emit entries that the domain
     * actually carries — AWS omits the keys entirely when the feature is
     * unset, rather than emitting empty objects.
     */
    private void attachDomainOptionConfigs(ObjectNode domainConfig, Domain domain, long epochSeconds) {
        if (domain.getAccessPolicies() != null) {
            ObjectNode section = domainConfig.putObject("AccessPolicies");
            section.put("Options", service.accessPoliciesAsKept(domain));
            section.set("Status", configStatusNode(epochSeconds));
        }
        if (domain.getVpcOptions() != null) {
            ObjectNode section = domainConfig.putObject("VPCOptions");
            section.set("Options", toVpcOptionsNode(domain.getVpcOptions()));
            section.set("Status", configStatusNode(epochSeconds));
        }
        if (domain.getAdvancedSecurityOptions() != null) {
            ObjectNode section = domainConfig.putObject("AdvancedSecurityOptions");
            section.set("Options", toAdvancedSecurityNode(domain.getAdvancedSecurityOptions()));
            section.set("Status", configStatusNode(epochSeconds));
        }
        if (domain.getEncryptionAtRestOptions() != null) {
            ObjectNode section = domainConfig.putObject("EncryptionAtRestOptions");
            section.set("Options", toEncryptionAtRestNode(domain.getEncryptionAtRestOptions()));
            section.set("Status", configStatusNode(epochSeconds));
        }
        if (domain.getNodeToNodeEncryptionOptions() != null) {
            ObjectNode section = domainConfig.putObject("NodeToNodeEncryptionOptions");
            section.set("Options", toNodeToNodeEncryptionNode(domain.getNodeToNodeEncryptionOptions()));
            section.set("Status", configStatusNode(epochSeconds));
        }
        if (domain.getDomainEndpointOptions() != null) {
            ObjectNode section = domainConfig.putObject("DomainEndpointOptions");
            section.set("Options", toDomainEndpointOptionsNode(domain.getDomainEndpointOptions()));
            section.set("Status", configStatusNode(epochSeconds));
        }
        ObjectNode advanced = domainConfig.putObject("AdvancedOptions");
        advanced.set("Options", toAdvancedOptionsNode(domain));
        advanced.set("Status", configStatusNode(epochSeconds));
        ObjectNode ipAddressType = domainConfig.putObject("IPAddressType");
        ipAddressType.put("Options", ipAddressTypeOf(domain));
        ipAddressType.set("Status", configStatusNode(epochSeconds));
        if (domain.getOffPeakWindowOptions() != null) {
            ObjectNode section = domainConfig.putObject("OffPeakWindowOptions");
            section.set("Options", toOffPeakWindowNode(domain.getOffPeakWindowOptions()));
            section.set("Status", configStatusNode(epochSeconds));
        }
        if (domain.getSoftwareUpdateOptions() != null) {
            ObjectNode section = domainConfig.putObject("SoftwareUpdateOptions");
            section.set("Options", toSoftwareUpdateNode(domain.getSoftwareUpdateOptions()));
            section.set("Status", configStatusNode(epochSeconds));
        }
    }

    private ObjectNode toAdvancedOptionsNode(Domain domain) {
        ObjectNode node = objectMapper.createObjectNode();
        new TreeMap<>(domain.getAdvancedOptions()).forEach(node::put);
        return node;
    }

    /** Records written before the address type was stored are reported as {@code ipv4}. */
    private static String ipAddressTypeOf(Domain domain) {
        return domain.getIpAddressType() != null
                ? domain.getIpAddressType() : OpenSearchService.DEFAULT_IP_ADDRESS_TYPE;
    }

    private ObjectNode toOffPeakWindowNode(OffPeakWindowOptions offPeak) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Enabled", Boolean.TRUE.equals(offPeak.getEnabled()));
        if (offPeak.getStartHours() != null) {
            ObjectNode start = node.putObject("OffPeakWindow").putObject("WindowStartTime");
            start.put("Hours", offPeak.getStartHours());
            start.put("Minutes", offPeak.getStartMinutes() != null ? offPeak.getStartMinutes() : 0L);
        }
        return node;
    }

    private ObjectNode toSoftwareUpdateNode(SoftwareUpdateOptions software) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("AutoSoftwareUpdateEnabled", Boolean.TRUE.equals(software.getAutoSoftwareUpdateEnabled()));
        return node;
    }

    private ObjectNode toVpcOptionsNode(VpcOptions vpc) {
        ObjectNode node = objectMapper.createObjectNode();
        ArrayNode subnets = node.putArray("SubnetIds");
        vpc.getSubnetIds().forEach(subnets::add);
        ArrayNode sgs = node.putArray("SecurityGroupIds");
        vpc.getSecurityGroupIds().forEach(sgs::add);
        ArrayNode azs = node.putArray("AvailabilityZones");
        vpc.getAvailabilityZones().forEach(azs::add);
        if (vpc.getVpcId() != null) {
            node.put("VPCId", vpc.getVpcId());
        }
        return node;
    }

    private ObjectNode toAdvancedSecurityNode(AdvancedSecurityOptions adv) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Enabled", adv.isEnabled());
        node.put("InternalUserDatabaseEnabled", adv.isInternalUserDatabaseEnabled());
        node.put("AnonymousAuthEnabled", adv.isAnonymousAuthEnabled());
        if (adv.getAnonymousAuthDisableDate() != null) {
            node.put("AnonymousAuthDisableDate", adv.getAnonymousAuthDisableDate());
        }
        // Only echo username + ARN — never master password (AWS doesn't either).
        if (adv.getMasterUserOptions() != null) {
            ObjectNode mu = node.putObject("MasterUserOptions");
            if (adv.getMasterUserOptions().getMasterUserName() != null) {
                mu.put("MasterUserName", adv.getMasterUserOptions().getMasterUserName());
            }
            if (adv.getMasterUserOptions().getMasterUserArn() != null) {
                mu.put("MasterUserARN", adv.getMasterUserOptions().getMasterUserArn());
            }
        }
        return node;
    }

    private ObjectNode toEncryptionAtRestNode(EncryptionAtRestOptions enc) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Enabled", enc.isEnabled());
        if (enc.getKmsKeyId() != null) {
            node.put("KmsKeyId", enc.getKmsKeyId());
        }
        return node;
    }

    private ObjectNode toNodeToNodeEncryptionNode(NodeToNodeEncryptionOptions n2n) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Enabled", n2n.isEnabled());
        return node;
    }

    private ObjectNode toDomainEndpointOptionsNode(DomainEndpointOptions deo) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("EnforceHTTPS", deo.isEnforceHttps());
        node.put("TLSSecurityPolicy", deo.getTlsSecurityPolicy());
        node.put("CustomEndpointEnabled", deo.isCustomEndpointEnabled());
        if (deo.getCustomEndpoint() != null) {
            node.put("CustomEndpoint", deo.getCustomEndpoint());
        }
        if (deo.getCustomEndpointCertificateArn() != null) {
            node.put("CustomEndpointCertificateArn", deo.getCustomEndpointCertificateArn());
        }
        return node;
    }

    private ObjectNode toClusterConfigNode(ClusterConfig cc) {
        ObjectNode node = objectMapper.createObjectNode();
        if (cc == null) {
            node.put("InstanceType", "m5.large.search");
            node.put("InstanceCount", 1);
            node.put("DedicatedMasterEnabled", false);
            node.put("ZoneAwarenessEnabled", false);
        } else {
            node.put("InstanceType", cc.getInstanceType());
            node.put("InstanceCount", cc.getInstanceCount());
            node.put("DedicatedMasterEnabled", cc.isDedicatedMasterEnabled());
            node.put("ZoneAwarenessEnabled", cc.isZoneAwarenessEnabled());
            if (cc.getAvailabilityZoneCount() != null) {
                node.putObject("ZoneAwarenessConfig").put("AvailabilityZoneCount", cc.getAvailabilityZoneCount());
            }
            if (cc.getDedicatedMasterType() != null) {
                node.put("DedicatedMasterType", cc.getDedicatedMasterType());
            }
            if (cc.getDedicatedMasterCount() != null) {
                node.put("DedicatedMasterCount", cc.getDedicatedMasterCount());
            }
        }
        return node;
    }

    private ObjectNode toEbsOptionsNode(EbsOptions ebs) {
        ObjectNode node = objectMapper.createObjectNode();
        if (ebs == null) {
            node.put("EBSEnabled", true);
            node.put("VolumeType", "gp2");
            node.put("VolumeSize", 10);
        } else {
            node.put("EBSEnabled", ebs.isEbsEnabled());
            node.put("VolumeType", ebs.getVolumeType());
            node.put("VolumeSize", ebs.getVolumeSize());
            if (ebs.getIops() != null) {
                node.put("Iops", ebs.getIops());
            }
            if (ebs.getThroughput() != null) {
                node.put("Throughput", ebs.getThroughput());
            }
        }
        return node;
    }

    private ObjectNode configStatusNode(long epochSeconds) {
        ObjectNode status = objectMapper.createObjectNode();
        status.put("CreationDate", epochSeconds);
        status.put("UpdateDate", epochSeconds);
        status.put("State", "Active");
        return status;
    }

    private ClusterConfig parseClusterConfig(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        // Omitted fields stay null so the service only applies what the request supplied.
        ClusterConfig cc = new ClusterConfig();
        cc.setInstanceType(node.has("InstanceType") ? JsonNodes.asText(node.get("InstanceType")) : null);
        cc.setInstanceCount(node.has("InstanceCount") ? JsonNodes.asInt(node.get("InstanceCount"), 0) : null);
        cc.setDedicatedMasterEnabled(node.has("DedicatedMasterEnabled")
                ? JsonNodes.asBoolean(node.get("DedicatedMasterEnabled"), false) : null);
        cc.setZoneAwarenessEnabled(node.has("ZoneAwarenessEnabled")
                ? JsonNodes.asBoolean(node.get("ZoneAwarenessEnabled"), false) : null);
        JsonNode azCount = node.path("ZoneAwarenessConfig").path("AvailabilityZoneCount");
        cc.setAvailabilityZoneCount(azCount.isNumber() ? JsonNodes.asInt(azCount, 0) : null);
        cc.setDedicatedMasterType(node.has("DedicatedMasterType") ? JsonNodes.asText(node.get("DedicatedMasterType")) : null);
        cc.setDedicatedMasterCount(node.has("DedicatedMasterCount") ? JsonNodes.asInt(node.get("DedicatedMasterCount"), 0) : null);
        return cc;
    }

    private EbsOptions parseEbsOptions(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        // Omitted fields stay null so the service only applies what the request supplied.
        EbsOptions ebs = new EbsOptions();
        ebs.setEbsEnabled(node.has("EBSEnabled") ? JsonNodes.asBoolean(node.get("EBSEnabled"), false) : null);
        ebs.setVolumeType(node.has("VolumeType") ? JsonNodes.asText(node.get("VolumeType")) : null);
        ebs.setVolumeSize(node.has("VolumeSize") ? JsonNodes.asInt(node.get("VolumeSize"), 0) : null);
        ebs.setIops(node.has("Iops") ? JsonNodes.asInt(node.get("Iops"), 0) : null);
        ebs.setThroughput(node.has("Throughput") ? JsonNodes.asInt(node.get("Throughput"), 0) : null);
        return ebs;
    }

    /** {@code AdvancedOptions} as given; null when the request leaves it out. */
    private static Map<String, String> parseAdvancedOptions(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        Map<String, String> options = new LinkedHashMap<>();
        node.properties().forEach(entry -> options.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return options;
    }

    private static OffPeakWindowOptions parseOffPeakWindowOptions(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        JsonNode start = node.path("OffPeakWindow").path("WindowStartTime");
        return new OffPeakWindowOptions(
                node.has("Enabled") ? JsonNodes.asBoolean(node.get("Enabled"), false) : null,
                start.path("Hours").isNumber() ? JsonNodes.asLong(start.get("Hours"), 0L) : null,
                start.path("Minutes").isNumber() ? JsonNodes.asLong(start.get("Minutes"), 0L) : null);
    }

    private static SoftwareUpdateOptions parseSoftwareUpdateOptions(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        return new SoftwareUpdateOptions(node.has("AutoSoftwareUpdateEnabled")
                ? JsonNodes.asBoolean(node.get("AutoSoftwareUpdateEnabled"), false) : null);
    }

    private VpcOptions parseVpcOptions(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        VpcOptions opts = new VpcOptions();
        List<String> subnets = new ArrayList<>();
        node.path("SubnetIds").forEach(n -> subnets.add(JsonNodes.asText(n)));
        opts.setSubnetIds(subnets);
        List<String> sgs = new ArrayList<>();
        node.path("SecurityGroupIds").forEach(n -> sgs.add(JsonNodes.asText(n)));
        opts.setSecurityGroupIds(sgs);
        // AvailabilityZones / VPCId are AWS-derived in real life (placement
        // engine reads them from the subnets), but Terraform plans round-trip
        // whatever was last seen, so accept them on update too.
        List<String> azs = new ArrayList<>();
        node.path("AvailabilityZones").forEach(n -> azs.add(JsonNodes.asText(n)));
        opts.setAvailabilityZones(azs);
        if (node.has("VPCId")) {
            opts.setVpcId(JsonNodes.asText(node.get("VPCId")));
        }
        return opts;
    }

    private AdvancedSecurityOptions parseAdvancedSecurityOptions(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        AdvancedSecurityOptions opts = new AdvancedSecurityOptions();
        if (node.has("Enabled")) {
            opts.setEnabled(JsonNodes.asBoolean(node.get("Enabled"), false));
        }
        if (node.has("InternalUserDatabaseEnabled")) {
            opts.setInternalUserDatabaseEnabled(JsonNodes.asBoolean(node.get("InternalUserDatabaseEnabled"), false));
        }
        if (node.has("AnonymousAuthEnabled")) {
            opts.setAnonymousAuthEnabled(JsonNodes.asBoolean(node.get("AnonymousAuthEnabled"), false));
        }
        if (node.has("AnonymousAuthDisableDate")) {
            opts.setAnonymousAuthDisableDate(JsonNodes.asText(node.get("AnonymousAuthDisableDate")));
        }
        JsonNode mu = node.path("MasterUserOptions");
        if (!mu.isMissingNode() && !mu.isNull()) {
            AdvancedSecurityOptions.MasterUserOptions m = new AdvancedSecurityOptions.MasterUserOptions();
            if (mu.has("MasterUserName")) {
                m.setMasterUserName(JsonNodes.asText(mu.get("MasterUserName")));
            }
            if (mu.has("MasterUserARN")) {
                m.setMasterUserArn(JsonNodes.asText(mu.get("MasterUserARN")));
            }
            if (mu.has("MasterUserPassword")) {
                // Held only until the service hashes it; it is never stored or answered.
                m.setMasterUserPassword(JsonNodes.asText(mu.get("MasterUserPassword")));
            }
            opts.setMasterUserOptions(m);
        }
        return opts;
    }

    private EncryptionAtRestOptions parseEncryptionAtRestOptions(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        EncryptionAtRestOptions opts = new EncryptionAtRestOptions();
        if (node.has("Enabled")) {
            opts.setEnabled(JsonNodes.asBoolean(node.get("Enabled"), false));
        }
        if (node.has("KmsKeyId")) {
            opts.setKmsKeyId(JsonNodes.asText(node.get("KmsKeyId")));
        }
        return opts;
    }

    private NodeToNodeEncryptionOptions parseNodeToNodeEncryptionOptions(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        NodeToNodeEncryptionOptions opts = new NodeToNodeEncryptionOptions();
        if (node.has("Enabled")) {
            opts.setEnabled(JsonNodes.asBoolean(node.get("Enabled"), false));
        }
        return opts;
    }

    /** The options a request sets, the ones it leaves out as they are in {@code current}. */
    private DomainEndpointOptions parseDomainEndpointOptions(JsonNode node, DomainEndpointOptions current) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        DomainEndpointOptions opts = new DomainEndpointOptions();
        if (current != null) {
            opts.setEnforceHttps(current.isEnforceHttps());
            opts.setTlsSecurityPolicy(current.getTlsSecurityPolicy());
            opts.setCustomEndpointEnabled(current.isCustomEndpointEnabled());
            opts.setCustomEndpoint(current.getCustomEndpoint());
            opts.setCustomEndpointCertificateArn(current.getCustomEndpointCertificateArn());
        }
        if (node.has("EnforceHTTPS")) {
            opts.setEnforceHttps(JsonNodes.asBoolean(node.get("EnforceHTTPS"), false));
        }
        if (node.has("TLSSecurityPolicy")) {
            opts.setTlsSecurityPolicy(JsonNodes.asText(node.get("TLSSecurityPolicy")));
        }
        if (node.has("CustomEndpointEnabled")) {
            opts.setCustomEndpointEnabled(JsonNodes.asBoolean(node.get("CustomEndpointEnabled"), false));
        }
        if (node.has("CustomEndpoint")) {
            opts.setCustomEndpoint(JsonNodes.asText(node.get("CustomEndpoint")));
        }
        if (node.has("CustomEndpointCertificateArn")) {
            opts.setCustomEndpointCertificateArn(JsonNodes.asText(node.get("CustomEndpointCertificateArn")));
        }
        return opts;
    }

    /**
     * The tags a request carries, refused unless as the model has them: a list of structures, each with a {@code Key}
     * and a {@code Value} of text within their lengths. What the IAM check reads as tags is then what a domain gets.
     */
    private Map<String, String> parseTags(JsonNode node) {
        Map<String, String> tags = new HashMap<>();
        if (node == null || node.isMissingNode() || node.isNull()) {
            return tags;
        }
        if (!node.isArray()) {
            throw new AwsException("ValidationException", "TagList must be a list of tags.", 400);
        }
        for (JsonNode tag : node) {
            JsonNode key = tag.path("Key");
            JsonNode value = tag.path("Value");
            if (!key.isString() || JsonNodes.asText(key).isEmpty() || JsonNodes.asText(key).length() > TAG_KEY_MAX_LENGTH
                    || !value.isString() || JsonNodes.asText(value).length() > TAG_VALUE_MAX_LENGTH) {
                throw new AwsException("ValidationException", "Each tag needs a Key of 1 to " + TAG_KEY_MAX_LENGTH
                        + " characters and a Value of up to " + TAG_VALUE_MAX_LENGTH + " characters.", 400);
            }
            tags.put(JsonNodes.asText(key), JsonNodes.asText(value));
        }
        return tags;
    }
}
