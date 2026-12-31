package io.floci.aws.services.cloudmap;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsJson11Controller;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.services.cloudmap.CloudMapService.NamespaceFilter;
import io.floci.aws.services.cloudmap.model.Instance;
import io.floci.aws.services.cloudmap.model.Namespace;
import io.floci.aws.services.cloudmap.model.Operation;
import io.floci.aws.services.cloudmap.model.Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Cloud Map (servicediscovery) JSON 1.1 handler. Dispatched from
 * {@link AwsJson11Controller} under the {@code Route53AutoNaming_v20170314.} target prefix.
 */
@ApplicationScoped
public class CloudMapHandler {

    private static final Logger LOG = Logger.getLogger(CloudMapHandler.class);
    private static final long DEFAULT_SOA_TTL = 15;

    private final CloudMapService service;
    private final ObjectMapper objectMapper;

    @Inject
    public CloudMapHandler(CloudMapService service, ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
    }

    public Response handle(String action, JsonNode request, String region) {
        LOG.debugv("CloudMap action: {0}", action);
        try {
            return switch (action) {
                case "CreateHttpNamespace" -> opResponse(service.createHttpNamespace(
                        text(request, "Name"), text(request, "CreatorRequestId"),
                        text(request, "Description"), parseTags(request), region));
                case "CreatePublicDnsNamespace" -> opResponse(service.createPublicDnsNamespace(
                        text(request, "Name"), text(request, "CreatorRequestId"),
                        text(request, "Description"), parseTags(request), region));
                case "CreatePrivateDnsNamespace" -> opResponse(service.createPrivateDnsNamespace(
                        text(request, "Name"), text(request, "Vpc"), text(request, "CreatorRequestId"),
                        text(request, "Description"), parseTags(request), region));
                case "GetNamespace" -> handleGetNamespace(request, region);
                case "ListNamespaces" -> handleListNamespaces(request, region);
                case "DeleteNamespace" -> opResponse(service.deleteNamespace(text(request, "Id"), region));
                case "UpdateHttpNamespace" -> handleUpdateNamespace(action, "HTTP", request, region);
                case "UpdatePublicDnsNamespace" -> handleUpdateNamespace(action, "DNS_PUBLIC", request, region);
                case "UpdatePrivateDnsNamespace" -> handleUpdateNamespace(action, "DNS_PRIVATE", request, region);
                case "GetOperation" -> handleGetOperation(request, region);
                case "ListOperations" -> handleListOperations(request, region);
                case "CreateService" -> handleCreateService(request, region);
                case "GetService" -> handleGetService(request, region);
                case "ListServices" -> handleListServices(request, region);
                case "DeleteService" -> handleDeleteService(request, region);
                case "UpdateService" -> handleUpdateService(request, region);
                case "GetServiceAttributes" -> handleGetServiceAttributes(request, region);
                case "UpdateServiceAttributes" -> handleUpdateServiceAttributes(request, region);
                case "DeleteServiceAttributes" -> handleDeleteServiceAttributes(request, region);
                case "UpdateInstanceCustomHealthStatus" -> handleUpdateInstanceCustomHealthStatus(request, region);
                case "RegisterInstance" -> opResponse(service.registerInstance(
                        text(request, "ServiceId"), text(request, "InstanceId"),
                        text(request, "CreatorRequestId"), parseAttributes(request.path("Attributes")), region));
                case "DeregisterInstance" -> opResponse(service.deregisterInstance(
                        text(request, "ServiceId"), text(request, "InstanceId"), region));
                case "GetInstance" -> handleGetInstance(request, region);
                case "ListInstances" -> handleListInstances(request, region);
                case "GetInstancesHealthStatus" -> handleGetInstancesHealthStatus(request, region);
                case "DiscoverInstances" -> handleDiscoverInstances(request, region);
                case "DiscoverInstancesRevision" -> handleDiscoverInstancesRevision(request, region);
                case "TagResource" -> handleTagResource(request, region);
                case "UntagResource" -> handleUntagResource(request, region);
                case "ListTagsForResource" -> handleListTagsForResource(request, region);
                default -> Response.status(400)
                        .entity(new AwsErrorResponse("UnknownOperationException",
                                "Operation " + action + " is not supported."))
                        .build();
            };
        } catch (AwsException e) {
            return Response.status(e.getHttpStatus())
                    .entity(new AwsErrorResponse(e.jsonType(), e.getMessage()))
                    .build();
        } catch (Exception e) {
            LOG.errorv("CloudMap error processing action {0}: {1}", action, e.getMessage());
            return Response.status(500)
                    .entity(new AwsErrorResponse("InternalFailure", e.getMessage()))
                    .build();
        }
    }

    // ──────────────────────────── Namespaces ────────────────────────────

    private Response handleGetNamespace(JsonNode request, String region) {
        Namespace ns = service.getNamespace(text(request, "Id"), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Namespace", buildNamespaceNode(ns));
        return Response.ok(response).build();
    }

    private Response handleListNamespaces(JsonNode request, String region) {
        PaginatedResult<Namespace> page = service.listNamespaces(region, parseNamespaceFilters(request),
                Pagination.parseMaxResults(request, "MaxResults", "InvalidInput"),
                Pagination.parseNextToken(request, "NextToken", "InvalidInput"));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = response.putArray("Namespaces");
        for (Namespace ns : page.items()) {
            arr.add(buildNamespaceNode(ns));
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleUpdateNamespace(String action, String type, JsonNode request, String region) {
        CloudMapRequestShapes.check(action, request);
        JsonNode change = request.path("Namespace");
        JsonNode soaTtl = change.path("Properties").path("DnsProperties").path("SOA").path("TTL");
        return opResponse(service.updateNamespace(text(request, "Id"), type, text(change, "Description"),
                soaTtl.isNumber() ? soaTtl.asLong() : null, region));
    }

    // ──────────────────────────── Operations ────────────────────────────

    private Response handleGetOperation(JsonNode request, String region) {
        Operation op = service.getOperation(text(request, "OperationId"), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Operation", buildOperationNode(op));
        return Response.ok(response).build();
    }

    private Response handleListOperations(JsonNode request, String region) {
        Map<String, List<String>> filters = parseFilters(request);
        PaginatedResult<Operation> page = service.listOperations(
                region, filters, Pagination.parseMaxResults(request, "MaxResults", "InvalidInput"),
                Pagination.parseNextToken(request, "NextToken", "InvalidInput"));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = response.putArray("Operations");
        for (Operation op : page.items()) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("Id", op.getId());
            node.put("Status", op.getStatus());
            arr.add(node);
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    // ──────────────────────────── Services ────────────────────────────

    private Response handleCreateService(JsonNode request, String region) {
        Service created = service.createService(
                text(request, "Name"), text(request, "NamespaceId"), text(request, "CreatorRequestId"),
                text(request, "Description"), rawJson(request.path("DnsConfig")),
                rawJson(request.path("HealthCheckConfig")), objectJson(request.path("HealthCheckCustomConfig")),
                text(request, "Type"), parseTags(request), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Service", buildServiceNode(created));
        return Response.ok(response).build();
    }

    private Response handleGetService(JsonNode request, String region) {
        Service s = service.getService(text(request, "Id"), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Service", buildServiceNode(s));
        return Response.ok(response).build();
    }

    private Response handleListServices(JsonNode request, String region) {
        Map<String, List<String>> filters = parseFilters(request);
        String namespaceId = filters.containsKey("NAMESPACE_ID") && !filters.get("NAMESPACE_ID").isEmpty()
                ? filters.get("NAMESPACE_ID").get(0) : null;
        PaginatedResult<Service> page = service.listServices(
                region, namespaceId, Pagination.parseMaxResults(request, "MaxResults", "InvalidInput"),
                Pagination.parseNextToken(request, "NextToken", "InvalidInput"));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = response.putArray("Services");
        for (Service s : page.items()) {
            arr.add(buildServiceSummaryNode(s));
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleDeleteService(JsonNode request, String region) {
        service.deleteService(text(request, "Id"), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUpdateService(JsonNode request, String region) {
        CloudMapRequestShapes.check("UpdateService", request);
        return opResponse(service.updateServiceSettings(text(request, "Id"), request.path("Service"), region));
    }

    private Response handleGetServiceAttributes(JsonNode request, String region) {
        CloudMapRequestShapes.check("GetServiceAttributes", request);
        Service s = service.getService(text(request, "ServiceId"), region);
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode node = response.putObject("ServiceAttributes");
        node.put("ServiceArn", s.getArn());
        node.put("ResourceOwner", AwsArnUtils.parse(s.getArn()).accountId());
        node.set("Attributes", attributesNode(s.getAttributes()));
        return Response.ok(response).build();
    }

    private Response handleUpdateServiceAttributes(JsonNode request, String region) {
        CloudMapRequestShapes.check("UpdateServiceAttributes", request);
        service.updateServiceAttributes(text(request, "ServiceId"), parseAttributes(request.path("Attributes")),
                region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDeleteServiceAttributes(JsonNode request, String region) {
        CloudMapRequestShapes.check("DeleteServiceAttributes", request);
        List<String> keys = new ArrayList<>();
        request.path("Attributes").forEach(key -> keys.add(JsonNodes.asText(key)));
        service.deleteServiceAttributes(text(request, "ServiceId"), keys, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    // ──────────────────────────── Instances ────────────────────────────

    private Response handleUpdateInstanceCustomHealthStatus(JsonNode request, String region) {
        CloudMapRequestShapes.check("UpdateInstanceCustomHealthStatus", request);
        service.updateInstanceCustomHealthStatus(text(request, "ServiceId"), text(request, "InstanceId"),
                text(request, "Status"), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleGetInstance(JsonNode request, String region) {
        Instance instance = service.getInstance(text(request, "ServiceId"), text(request, "InstanceId"), region);
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode node = response.putObject("Instance");
        node.put("Id", instance.getInstanceId());
        if (instance.getCreatorRequestId() != null) {
            node.put("CreatorRequestId", instance.getCreatorRequestId());
        }
        node.set("Attributes", attributesNode(instance.getAttributes()));
        return Response.ok(response).build();
    }

    private Response handleListInstances(JsonNode request, String region) {
        PaginatedResult<Instance> page = service.listInstances(text(request, "ServiceId"), region,
                Pagination.parseMaxResults(request, "MaxResults", "InvalidInput"),
                Pagination.parseNextToken(request, "NextToken", "InvalidInput"));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = response.putArray("Instances");
        for (Instance i : page.items()) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("Id", i.getInstanceId());
            node.set("Attributes", attributesNode(i.getAttributes()));
            arr.add(node);
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleGetInstancesHealthStatus(JsonNode request, String region) {
        List<String> ids = new ArrayList<>();
        request.path("Instances").forEach(n -> ids.add(JsonNodes.asText(n)));
        Map<String, String> status = service.getInstancesHealthStatus(text(request, "ServiceId"), ids, region);
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode statusNode = response.putObject("Status");
        status.forEach(statusNode::put);
        return Response.ok(response).build();
    }

    // ──────────────────────────── Discovery ────────────────────────────

    private Response handleDiscoverInstances(JsonNode request, String region) {
        CloudMapRequestShapes.check("DiscoverInstances", request);
        rejectReservedDiscoveryFilterKeys(request.path("QueryParameters"), "QueryParameters");
        rejectReservedDiscoveryFilterKeys(request.path("OptionalParameters"), "OptionalParameters");
        Integer maxResults = request.has("MaxResults") ? JsonNodes.asInt(request.path("MaxResults"), 0) : null;
        CloudMapService.DiscoverResult result = service.discoverInstances(
                text(request, "NamespaceName"), text(request, "ServiceName"),
                text(request, "HealthStatus"), parseAttributes(request.path("QueryParameters")),
                parseAttributes(request.path("OptionalParameters")), maxResults, region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = response.putArray("Instances");
        for (Instance i : result.instances()) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("InstanceId", i.getInstanceId());
            node.put("NamespaceName", text(request, "NamespaceName"));
            node.put("ServiceName", text(request, "ServiceName"));
            node.put("HealthStatus", i.getHealthStatus());
            node.set("Attributes", attributesNode(i.getAttributes()));
            arr.add(node);
        }
        response.put("InstancesRevision", result.revision());
        return Response.ok(response).build();
    }

    private Response handleDiscoverInstancesRevision(JsonNode request, String region) {
        long revision = service.discoverInstancesRevision(
                text(request, "NamespaceName"), text(request, "ServiceName"), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("InstancesRevision", revision);
        return Response.ok(response).build();
    }

    // ──────────────────────────── Tags ────────────────────────────

    private Response handleTagResource(JsonNode request, String region) {
        service.tagResource(text(request, "ResourceARN"), parseTags(request), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUntagResource(JsonNode request, String region) {
        List<String> keys = new ArrayList<>();
        request.path("TagKeys").forEach(k -> keys.add(JsonNodes.asText(k)));
        service.untagResource(text(request, "ResourceARN"), keys, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListTagsForResource(JsonNode request, String region) {
        Map<String, String> tags = service.listTagsForResource(text(request, "ResourceARN"), region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = response.putArray("Tags");
        tags.forEach((k, v) -> {
            ObjectNode tagNode = objectMapper.createObjectNode();
            tagNode.put("Key", k);
            tagNode.put("Value", v);
            arr.add(tagNode);
        });
        return Response.ok(response).build();
    }

    // ──────────────────────────── Builders ────────────────────────────

    private Response opResponse(Operation op) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("OperationId", op.getId());
        return Response.ok(response).build();
    }

    private ObjectNode buildNamespaceNode(Namespace ns) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Id", ns.getId());
        node.put("Arn", ns.getArn());
        node.put("Name", ns.getName());
        node.put("Type", ns.getType());
        if (ns.getDescription() != null) {
            node.put("Description", ns.getDescription());
        }
        node.put("ServiceCount", ns.getServiceCount());
        if (ns.getCreateDate() != null) {
            node.put("CreateDate", ns.getCreateDate().getEpochSecond());
        }
        if (ns.getCreatorRequestId() != null) {
            node.put("CreatorRequestId", ns.getCreatorRequestId());
        }
        node.set("Properties", buildNamespaceProperties(ns));
        return node;
    }

    private ObjectNode buildNamespaceProperties(Namespace ns) {
        ObjectNode props = objectMapper.createObjectNode();
        if (!"HTTP".equals(ns.getType())) {
            ObjectNode dns = props.putObject("DnsProperties");
            if (ns.getHostedZoneId() != null) {
                dns.put("HostedZoneId", ns.getHostedZoneId());
            }
            dns.putObject("SOA").put("TTL", ns.getSoaTtl() == null ? DEFAULT_SOA_TTL : ns.getSoaTtl());
        }
        props.putObject("HttpProperties").put("HttpName", ns.getName());
        return props;
    }

    private ObjectNode buildServiceNode(Service s) {
        ObjectNode node = buildServiceSummaryNode(s);
        if (s.getNamespaceId() != null) {
            node.put("NamespaceId", s.getNamespaceId());
        }
        if (s.getCreatorRequestId() != null) {
            node.put("CreatorRequestId", s.getCreatorRequestId());
        }
        return node;
    }

    private ObjectNode buildServiceSummaryNode(Service s) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Id", s.getId());
        node.put("Arn", s.getArn());
        node.put("Name", s.getName());
        if (s.getType() != null) {
            node.put("Type", s.getType());
        }
        if (s.getDescription() != null) {
            node.put("Description", s.getDescription());
        }
        node.put("InstanceCount", s.getInstanceCount());
        setRawJson(node, "DnsConfig", s.getDnsConfig());
        setRawJson(node, "HealthCheckConfig", s.getHealthCheckConfig());
        setRawJson(node, "HealthCheckCustomConfig", s.getHealthCheckCustomConfig());
        if (s.getCreateDate() != null) {
            node.put("CreateDate", s.getCreateDate().getEpochSecond());
        }
        return node;
    }

    private ObjectNode buildOperationNode(Operation op) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Id", op.getId());
        node.put("Type", op.getType());
        node.put("Status", op.getStatus());
        if (op.getErrorMessage() != null) {
            node.put("ErrorMessage", op.getErrorMessage());
        }
        if (op.getErrorCode() != null) {
            node.put("ErrorCode", op.getErrorCode());
        }
        if (op.getCreateDate() != null) {
            node.put("CreateDate", op.getCreateDate().getEpochSecond());
        }
        if (op.getUpdateDate() != null) {
            node.put("UpdateDate", op.getUpdateDate().getEpochSecond());
        }
        ObjectNode targets = node.putObject("Targets");
        op.getTargets().forEach(targets::put);
        return node;
    }

    private ObjectNode attributesNode(Map<String, String> attributes) {
        ObjectNode node = objectMapper.createObjectNode();
        if (attributes != null) {
            attributes.forEach(node::put);
        }
        return node;
    }

    // ──────────────────────────── Parsing ────────────────────────────

    private Map<String, List<String>> parseFilters(JsonNode request) {
        Map<String, List<String>> filters = new LinkedHashMap<>();
        JsonNode filtersNode = request.path("Filters");
        if (filtersNode.isArray()) {
            for (JsonNode f : filtersNode) {
                String name = JsonNodes.asText(f.path("Name"), null);
                if (name == null) {
                    continue;
                }
                List<String> values = new ArrayList<>();
                f.path("Values").forEach(v -> values.add(JsonNodes.asText(v)));
                filters.put(name, values);
            }
        }
        return filters;
    }

    private List<NamespaceFilter> parseNamespaceFilters(JsonNode request) {
        List<NamespaceFilter> filters = new ArrayList<>();
        for (JsonNode f : request.path("Filters")) {
            List<String> values = new ArrayList<>();
            f.path("Values").forEach(v -> values.add(JsonNodes.asText(v)));
            filters.add(new NamespaceFilter(JsonNodes.asText(f.path("Name"), ""),
                    JsonNodes.asText(f.path("Condition"), "EQ"), values));
        }
        return filters;
    }

    private Map<String, String> parseAttributes(JsonNode attributesNode) {
        Map<String, String> attributes = new LinkedHashMap<>();
        if (attributesNode != null && attributesNode.isObject()) {
            attributesNode.properties().iterator().forEachRemaining(e -> attributes.put(e.getKey(), JsonNodes.asText(e.getValue())));
        }
        return attributes;
    }

    private void rejectReservedDiscoveryFilterKeys(JsonNode filters, String mapName) {
        if (filters.isObject()) {
            for (Map.Entry<String, JsonNode> entry : filters.properties()) {
                String key = entry.getKey();
                if (key.regionMatches(true, 0, "aws_", 0, 4)) {
                    throw new AwsException("InvalidInput", "Request " + mapName + " contains invalid attribute: ["
                            + key + "]. [aws_] prefix is reserved for AWS attributes.", 400);
                }
            }
        }
    }

    private Map<String, String> parseTags(JsonNode request) {
        Map<String, String> tags = new LinkedHashMap<>();
        JsonNode tagsNode = request.path("Tags");
        if (tagsNode.isArray()) {
            for (JsonNode tag : tagsNode) {
                String key = JsonNodes.asText(tag.path("Key"), null);
                if (key != null) {
                    tags.put(key, JsonNodes.asText(tag.path("Value"), null));
                }
            }
        }
        return tags;
    }

    private String text(JsonNode request, String field) {
        JsonNode node = request.path(field);
        return node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node, null);
    }

    private String rawJson(JsonNode node) {
        return (node != null && node.isObject() && !node.isEmpty()) ? node.toString() : null;
    }

    /** Unlike {@link #rawJson}, keeps {@code {}}: an empty HealthCheckCustomConfig still enables it. */
    private String objectJson(JsonNode node) {
        return node.isObject() ? node.toString() : null;
    }

    private void setRawJson(ObjectNode target, String field, String rawJson) {
        if (rawJson == null) {
            return;
        }
        try {
            target.set(field, objectMapper.readTree(rawJson));
        } catch (Exception e) {
            LOG.warnv("Failed to parse stored {0} JSON; field omitted. Value: {1}", field, rawJson);
        }
    }
}
