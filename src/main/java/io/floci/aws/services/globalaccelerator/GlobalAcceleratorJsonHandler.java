package io.floci.aws.services.globalaccelerator;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.globalaccelerator.model.AttachmentResource;
import io.floci.aws.services.globalaccelerator.model.CrossAccountAttachment;
import io.floci.aws.services.globalaccelerator.model.EndpointGroup;
import io.floci.aws.services.globalaccelerator.model.PortOverride;
import io.floci.aws.services.globalaccelerator.model.PortRange;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Global Accelerator management plane, JSON 1.1 under the
 * {@code GlobalAccelerator_V20180706} target prefix.
 *
 * <p>An operation that is not implemented falls through to {@code UnknownOperationException}
 * rather than a stub success, so a caller fails fast instead of stranding a waiter.
 */
@ApplicationScoped
public class GlobalAcceleratorJsonHandler {

    private final GlobalAcceleratorService service;
    private final ObjectMapper mapper;

    @Inject
    public GlobalAcceleratorJsonHandler(GlobalAcceleratorService service, ObjectMapper mapper) {
        this.service = service;
        this.mapper = mapper;
    }

    public Response handle(String action, JsonNode request) {
        return switch (action) {
            case "CreateAccelerator" -> Response.ok(Map.of("Accelerator", service.createAccelerator(
                    text(request, "Name"),
                    text(request, "IpAddressType"),
                    stringList(request.path("IpAddresses")),
                    bool(request, "Enabled"),
                    tagMap(request.path("Tags"))))).build();
            case "DescribeAccelerator" -> Response.ok(Map.of("Accelerator",
                    service.describeAccelerator(text(request, "AcceleratorArn")))).build();
            case "UpdateAccelerator" -> Response.ok(Map.of("Accelerator", service.updateAccelerator(
                    text(request, "AcceleratorArn"),
                    text(request, "Name"),
                    text(request, "IpAddressType"),
                    stringList(request.path("IpAddresses")),
                    bool(request, "Enabled")))).build();
            case "DeleteAccelerator" -> {
                service.deleteAccelerator(text(request, "AcceleratorArn"));
                yield Response.ok(Map.of()).build();
            }
            case "ListAccelerators" -> {
                checkPageFields(request);
                yield paged("Accelerators", service.listAccelerators(
                        integer(request, "MaxResults"), text(request, "NextToken")));
            }
            case "DescribeAcceleratorAttributes" -> Response.ok(Map.of("AcceleratorAttributes",
                    service.describeAcceleratorAttributes(text(request, "AcceleratorArn")))).build();
            case "UpdateAcceleratorAttributes" -> Response.ok(Map.of("AcceleratorAttributes",
                    service.updateAcceleratorAttributes(
                            text(request, "AcceleratorArn"),
                            bool(request, "FlowLogsEnabled"),
                            text(request, "FlowLogsS3Bucket"),
                            text(request, "FlowLogsS3Prefix")))).build();

            case "CreateListener" -> Response.ok(Map.of("Listener", service.createListener(
                    text(request, "AcceleratorArn"),
                    portRanges(request.path("PortRanges")),
                    text(request, "Protocol"),
                    text(request, "ClientAffinity")))).build();
            case "DescribeListener" -> Response.ok(Map.of("Listener",
                    service.describeListener(text(request, "ListenerArn")))).build();
            case "UpdateListener" -> Response.ok(Map.of("Listener", service.updateListener(
                    text(request, "ListenerArn"),
                    portRanges(request.path("PortRanges")),
                    text(request, "Protocol"),
                    text(request, "ClientAffinity")))).build();
            case "DeleteListener" -> {
                service.deleteListener(text(request, "ListenerArn"));
                yield Response.ok(Map.of()).build();
            }
            case "ListListeners" -> {
                checkPageFields(request);
                yield paged("Listeners", service.listListeners(text(request, "AcceleratorArn"),
                        integer(request, "MaxResults"), text(request, "NextToken")));
            }

            case "CreateEndpointGroup" -> Response.ok(Map.of("EndpointGroup", service.createEndpointGroup(
                    text(request, "ListenerArn"),
                    text(request, "EndpointGroupRegion"),
                    nodeOrNull(request, "EndpointConfigurations"),
                    floatValue(request, "TrafficDialPercentage"),
                    integer(request, "HealthCheckPort"),
                    text(request, "HealthCheckProtocol"),
                    text(request, "HealthCheckPath"),
                    integer(request, "HealthCheckIntervalSeconds"),
                    integer(request, "ThresholdCount"),
                    portOverrides(request.path("PortOverrides"))))).build();
            case "DescribeEndpointGroup" -> Response.ok(Map.of("EndpointGroup",
                    service.describeEndpointGroup(text(request, "EndpointGroupArn")))).build();
            case "UpdateEndpointGroup" -> Response.ok(Map.of("EndpointGroup", service.updateEndpointGroup(
                    text(request, "EndpointGroupArn"),
                    nodeOrNull(request, "EndpointConfigurations"),
                    floatValue(request, "TrafficDialPercentage"),
                    integer(request, "HealthCheckPort"),
                    text(request, "HealthCheckProtocol"),
                    text(request, "HealthCheckPath"),
                    integer(request, "HealthCheckIntervalSeconds"),
                    integer(request, "ThresholdCount"),
                    portOverrides(request.path("PortOverrides"))))).build();
            case "DeleteEndpointGroup" -> {
                service.deleteEndpointGroup(text(request, "EndpointGroupArn"));
                yield Response.ok(Map.of()).build();
            }
            case "ListEndpointGroups" -> {
                checkPageFields(request);
                yield paged("EndpointGroups", service.listEndpointGroups(text(request, "ListenerArn"),
                        integer(request, "MaxResults"), text(request, "NextToken")));
            }
            case "AddEndpoints" -> {
                String endpointGroupArn = text(request, "EndpointGroupArn");
                EndpointGroup group = service.addEndpoints(endpointGroupArn,
                        nodeOrNull(request, "EndpointConfigurations"));
                yield Response.ok(Map.of(
                        "EndpointDescriptions", group.getEndpointDescriptions(),
                        "EndpointGroupArn", endpointGroupArn)).build();
            }
            case "RemoveEndpoints" -> {
                service.removeEndpoints(text(request, "EndpointGroupArn"),
                        endpointIdentifiers(request.path("EndpointIdentifiers")));
                yield Response.ok(Map.of()).build();
            }

            case "CreateCrossAccountAttachment", "DescribeCrossAccountAttachment", "UpdateCrossAccountAttachment",
                 "DeleteCrossAccountAttachment", "ListCrossAccountAttachments", "ListCrossAccountResources",
                 "ListCrossAccountResourceAccounts" -> crossAccount(action, request);

            case "TagResource" -> {
                service.tagResource(text(request, "ResourceArn"), tagMap(request.path("Tags")));
                yield Response.ok(Map.of()).build();
            }
            case "UntagResource" -> {
                service.untagResource(text(request, "ResourceArn"), stringList(request.path("TagKeys")));
                yield Response.ok(Map.of()).build();
            }
            case "ListTagsForResource" -> Response.ok(Map.of("Tags",
                    tagList(service.listTagsForResource(text(request, "ResourceArn"))))).build();

            default -> throw new AwsException("UnknownOperationException",
                    "Operation " + action + " is not supported by floci", 400);
        };
    }

    private Response crossAccount(String action, JsonNode request) {
        GlobalAcceleratorRequestShapes.check(action, request);
        String attachmentArn = text(request, "AttachmentArn");
        Integer maxResults = integer(request, "MaxResults");
        String nextToken = text(request, "NextToken");
        return switch (action) {
            case "CreateCrossAccountAttachment" -> attachment(service.createCrossAccountAttachment(
                    text(request, "IdempotencyToken"),
                    text(request, "Name"),
                    JsonNodes.asTexts(request.path("Principals")),
                    resources(request.path("Resources")),
                    tagMap(request.path("Tags"))));
            case "DescribeCrossAccountAttachment" -> attachment(service.describeCrossAccountAttachment(attachmentArn));
            case "UpdateCrossAccountAttachment" -> attachment(service.updateCrossAccountAttachment(
                    attachmentArn,
                    text(request, "Name"),
                    JsonNodes.asTexts(request.path("AddPrincipals")),
                    JsonNodes.asTexts(request.path("RemovePrincipals")),
                    resources(request.path("AddResources")),
                    resources(request.path("RemoveResources"))));
            case "DeleteCrossAccountAttachment" -> {
                service.deleteCrossAccountAttachment(attachmentArn);
                yield Response.ok(Map.of()).build();
            }
            case "ListCrossAccountAttachments" ->
                    paged("CrossAccountAttachments", service.listCrossAccountAttachments(maxResults, nextToken));
            case "ListCrossAccountResources" -> {
                PaginatedResult<CrossAccountAttachments.SharedResource> page = service.listCrossAccountResources(
                        text(request, "ResourceOwnerAwsAccountId"), text(request, "AcceleratorArn"),
                        maxResults, nextToken);
                yield paged("CrossAccountResources", new PaginatedResult<>(
                        page.items().stream().map(this::crossAccountResource).toList(), page.nextToken()));
            }
            case "ListCrossAccountResourceAccounts" -> Response.ok(Map.of("ResourceOwnerAwsAccountIds",
                    service.listCrossAccountResourceAccounts())).build();
            default -> throw new IllegalStateException("No cross-account operation " + action);
        };
    }

    private static Response attachment(CrossAccountAttachment attachment) {
        return Response.ok(Map.of("CrossAccountAttachment", attachment)).build();
    }

    private ObjectNode crossAccountResource(CrossAccountAttachments.SharedResource shared) {
        ObjectNode resource = mapper.createObjectNode().put("AttachmentArn", shared.attachmentArn());
        if (shared.resource().endpointId() != null) {
            resource.put("EndpointId", shared.resource().endpointId());
        } else {
            resource.put("Cidr", shared.resource().cidr());
        }
        return resource;
    }

    private static List<AttachmentResource> resources(JsonNode node) {
        List<AttachmentResource> resources = new ArrayList<>();
        for (JsonNode resource : node) {
            resources.add(new AttachmentResource(text(resource, "EndpointId"), text(resource, "Cidr"),
                    text(resource, "Region")));
        }
        return resources;
    }

    /**
     * Rejects a page size that is not an integer and a token that is not a string, so the JSON is
     * answered with the operation's own exception instead of a range error or a cast failure deeper in
     * the pager. The bounds themselves belong to the service, which also knows the parent resource.
     */
    private static void checkPageFields(JsonNode request) {
        JsonNode maxResults = request.get("MaxResults");
        if (maxResults != null && !maxResults.isNull()
                && (!maxResults.isIntegralNumber() || !JsonNodes.canConvertToInt(maxResults))) {
            throw new AwsException("InvalidArgumentException", "MaxResults must be between 1 and 100", 400);
        }
        JsonNode nextToken = request.get("NextToken");
        if (nextToken != null && !nextToken.isNull() && !nextToken.isString()) {
            throw new AwsException("InvalidNextTokenException", "Invalid NextToken", 400);
        }
    }

    /** Renders a page, omitting {@code NextToken} on the last one the way the API does. */
    private static Response paged(String member, PaginatedResult<?> page) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(member, page.items());
        if (page.nextToken() != null) {
            result.put("NextToken", page.nextToken());
        }
        return Response.ok(result).build();
    }

    private static String text(JsonNode request, String field) {
        JsonNode node = request.path(field);
        return node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
    }

    private static Boolean bool(JsonNode request, String field) {
        JsonNode node = request.path(field);
        return node.isMissingNode() || node.isNull() ? null : JsonNodes.asBoolean(node, false);
    }

    private static Integer integer(JsonNode request, String field) {
        JsonNode node = request.path(field);
        return node.isMissingNode() || node.isNull() ? null : JsonNodes.asInt(node, 0);
    }

    private static Float floatValue(JsonNode request, String field) {
        JsonNode node = request.path(field);
        return node.isMissingNode() || node.isNull() ? null : (float) JsonNodes.asDouble(node, 0.0);
    }

    private static JsonNode nodeOrNull(JsonNode request, String field) {
        JsonNode node = request.path(field);
        return node.isMissingNode() || node.isNull() ? null : node;
    }

    private static List<String> stringList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return null;
        }
        List<String> values = new ArrayList<>();
        node.forEach(element -> values.add(JsonNodes.asText(element)));
        return values;
    }

    private static List<String> endpointIdentifiers(JsonNode node) {
        if (node == null || !node.isArray()) {
            return null;
        }
        List<String> endpointIds = new ArrayList<>();
        node.forEach(element -> endpointIds.add(JsonNodes.asText(element.path("EndpointId"))));
        return endpointIds;
    }

    private List<PortRange> portRanges(JsonNode node) {
        if (node == null || !node.isArray()) {
            return null;
        }
        return mapper.convertValue(node, new TypeReference<List<PortRange>>() {});
    }

    private List<PortOverride> portOverrides(JsonNode node) {
        if (node == null || !node.isArray()) {
            return null;
        }
        return mapper.convertValue(node, new TypeReference<List<PortOverride>>() {});
    }

    private static Map<String, String> tagMap(JsonNode node) {
        if (node == null || !node.isArray()) {
            return null;
        }
        Map<String, String> tags = new LinkedHashMap<>();
        for (JsonNode tag : node) {
            String key = JsonNodes.asText(tag.path("Key"), null);
            if (key == null) {
                throw new AwsException("InvalidArgumentException", "Every tag must carry a Key.", 400);
            }
            tags.put(key, JsonNodes.asText(tag.path("Value"), ""));
        }
        return tags;
    }

    private ArrayNode tagList(Map<String, String> tags) {
        ArrayNode list = mapper.createArrayNode();
        tags.forEach((key, value) -> {
            ObjectNode tag = list.addObject();
            tag.put("Key", key);
            tag.put("Value", value);
        });
        return list;
    }
}
