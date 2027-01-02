package io.floci.aws.services.cloudcontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions.Handler;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayRoutingRuleCfnProvisioner;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;
import java.util.TreeSet;

@ApplicationScoped
public class CloudControlJsonHandler {

    private static final int DEFAULT_REQUEST_PAGE_SIZE = 20;

    private final CloudControlService service;
    private final ObjectMapper mapper;
    private final CloudControlHandlerAuthorizer authorizer;

    @Inject
    public CloudControlJsonHandler(CloudControlService service, ObjectMapper mapper,
                                   CloudControlHandlerAuthorizer authorizer) {
        this.service = service;
        this.mapper = mapper;
        this.authorizer = authorizer;
    }

    public Response handle(String action, JsonNode request, String region, String accountId) {
        return switch (action) {
            case "ListResources" -> listResources(request, region, accountId);
            case "GetResource" -> getResource(request, region, accountId);
            case "CreateResource" -> createResource(request, region, accountId);
            case "UpdateResource" -> updateResource(request, region, accountId);
            case "DeleteResource" -> deleteResource(request, region, accountId);
            case "GetResourceRequestStatus" -> progressResponse(
                    service.requestStatus(region, accountId, requestToken(action, request)));
            case "CancelResourceRequest" -> progressResponse(
                    service.cancelRequest(region, accountId, requestToken(action, request)));
            case "ListResourceRequests" -> listResourceRequests(request, region, accountId);
            default -> throw new AwsException("UnsupportedOperation",
                    "Operation " + action + " is not supported.", 400);
        };
    }

    private Response createResource(JsonNode request, String region, String accountId) {
        String typeName = required(request, "TypeName");
        String roleArn = assumableRole(request, accountId);
        return progressResponse(service.createResource(region, accountId, typeName,
                JsonNodes.asText(request.path("DesiredState"), null),
                authorizer.creates(typeName, roleArn, region, accountId)));
    }

    private Response updateResource(JsonNode request, String region, String accountId) {
        CloudControlRequestShapes.check("UpdateResource", request);
        String typeName = JsonNodes.asText(request.path("TypeName"));
        String identifier = JsonNodes.asText(request.path("Identifier"));
        String roleArn = assumableRole(request, accountId);
        return progressResponse(service.updateResource(region, accountId, typeName, identifier,
                JsonNodes.asText(request.path("PatchDocument")), (model, before, after) -> authorizer.updateRefusal(
                        typeName, identifier, model, before, after, roleArn, region, accountId)));
    }

    private Response deleteResource(JsonNode request, String region, String accountId) {
        String typeName = required(request, "TypeName");
        String identifier = required(request, "Identifier");
        String roleArn = assumableRole(request, accountId);
        return progressResponse(service.deleteResource(region, accountId, typeName, identifier, model ->
                authorizer.refusal(typeName, Handler.DELETE, identifier, model, roleArn, region, accountId)));
    }

    /** The role the request names, one its handler can run as, or null when it names none. */
    private String assumableRole(JsonNode request, String accountId) {
        String roleArn = JsonNodes.asText(request.path("RoleArn"), null);
        authorizer.requireAssumable(roleArn, accountId);
        return roleArn;
    }

    /** The resource model a listing selects by, the input its handler is called with, or null where it names none. */
    private JsonNode resourceModel(String text) {
        if (text == null) {
            return null;
        }
        try {
            JsonNode model = mapper.readTree(text);
            return model.isObject() ? model : null;
        } catch (JacksonException ignored) {
            // A model that does not parse gives the handler's request no value, as one leaving the property out does.
            return null;
        }
    }

    private Response getResource(JsonNode request, String region, String accountId) {
        String typeName = required(request, "TypeName");
        String identifier = required(request, "Identifier");
        String roleArn = assumableRole(request, accountId);
        CloudControlService.ResourceDescription resource = service.getResource(region, accountId, typeName, identifier,
                model -> authorizer.refusal(typeName, Handler.READ, identifier, model, roleArn, region, accountId));
        ObjectNode response = mapper.createObjectNode();
        response.put("TypeName", typeName);
        ObjectNode desc = response.putObject("ResourceDescription");
        desc.put("Identifier", resource.identifier());
        desc.put("Properties", resource.properties());
        return Response.ok(response).build();
    }

    private Response progressResponse(CloudControlService.ProgressEvent event) {
        ObjectNode response = mapper.createObjectNode();
        putProgress(response.putObject("ProgressEvent"), event);
        return Response.ok(response).build();
    }

    private static void putProgress(ObjectNode pe, CloudControlService.ProgressEvent event) {
        pe.put("TypeName", event.typeName());
        if (event.identifier() != null) {
            pe.put("Identifier", event.identifier());
        }
        pe.put("RequestToken", event.requestToken());
        pe.put("Operation", event.operation());
        pe.put("OperationStatus", event.operationStatus());
        if (event.eventTime() != null) {
            pe.put("EventTime", EpochSeconds.fromMillis(event.eventTime()));
        }
        if (event.errorCode() != null) {
            pe.put("ErrorCode", event.errorCode());
        }
        if (event.statusMessage() != null) {
            pe.put("StatusMessage", event.statusMessage());
        }
        if (event.resourceModel() != null) {
            pe.put("ResourceModel", event.resourceModel());
        }
    }

    private Response listResourceRequests(JsonNode request, String region, String accountId) {
        CloudControlRequestShapes.check("ListResourceRequests", request);
        JsonNode filter = request.path("ResourceRequestStatusFilter");
        CloudControlService.RequestPage page = service.listRequests(region, accountId,
                values(filter.path("Operations")), values(filter.path("OperationStatuses")),
                JsonNodes.asInt(request.path("MaxResults"), DEFAULT_REQUEST_PAGE_SIZE),
                JsonNodes.asText(request.path("NextToken"), null));
        ObjectNode response = mapper.createObjectNode();
        ArrayNode summaries = response.putArray("ResourceRequestStatusSummaries");
        page.requests().forEach(event -> putProgress(summaries.addObject(), event));
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private static Set<String> values(JsonNode list) {
        Set<String> values = new TreeSet<>();
        list.forEach(value -> values.add(JsonNodes.asText(value)));
        return values;
    }

    /**
     * Compatibility entry point for direct callers that do not have request context.
     */
    public Response handle(String action, JsonNode request, String region) {
        return handle(action, request, region, "000000000000");
    }

    /**
     * InvalidRequestException is the code Cloud Control declares for a malformed request, so it is
     * what an SDK maps onto a typed exception. ValidationException is not in the service model.
     */
    private String required(JsonNode request, String field) {
        String value = JsonNodes.asText(request.path(field), null);
        if (value == null || value.isBlank()) {
            throw new AwsException("InvalidRequestException", field + " is required.", 400);
        }
        return value;
    }

    private static String requestToken(String action, JsonNode request) {
        CloudControlRequestShapes.check(action, request);
        return JsonNodes.asText(request.path("RequestToken"));
    }

    private Response listResources(JsonNode request, String region, String accountId) {
        String typeName = required(request, "TypeName");
        String roleArn = assumableRole(request, accountId);
        JsonNode resourceModel = resourceModel(JsonNodes.asText(request.path("ResourceModel"), null));
        ObjectNode response = mapper.createObjectNode();
        response.put("TypeName", typeName);
        ArrayNode resources = response.putArray("ResourceDescriptions");
        String domainArn = ApiGatewayRoutingRuleCfnProvisioner.TYPE.equals(typeName) && resourceModel != null
                ? JsonNodes.asText(resourceModel.path("DomainNameArn"), null) : null;
        for (CloudControlService.ResourceDescription resource : service.listResources(region, accountId, typeName,
                () -> authorizer.listingRefusal(typeName, resourceModel, roleArn, region, accountId))) {
            if (domainArn != null && !domainArn.equals(mapper.readTree(resource.properties())
                    .path("DomainNameArn").stringValue())) {
                continue;
            }
            ObjectNode node = mapper.createObjectNode();
            node.put("Identifier", resource.identifier());
            node.put("Properties", resource.properties());
            resources.add(node);
        }
        return Response.ok(response).build();
    }
}
