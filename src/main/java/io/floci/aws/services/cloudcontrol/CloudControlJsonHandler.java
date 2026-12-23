package io.floci.aws.services.cloudcontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions.Handler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@ApplicationScoped
public class CloudControlJsonHandler {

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
            case "DeleteResource" -> deleteResource(request, region, accountId);
            case "GetResourceRequestStatus" -> progressResponse(
                    service.requestStatus(accountId, requestToken(request)));
            default -> throw new AwsException("UnsupportedOperation",
                    "Operation " + action + " is not supported.", 400);
        };
    }

    private Response createResource(JsonNode request, String region, String accountId) {
        String typeName = required(request, "TypeName");
        String roleArn = assumableRole(request, accountId);
        return progressResponse(service.createResource(region, accountId, typeName,
                JsonNodes.asText(request.path("DesiredState"), null),
                desiredState -> authorizer.createRefusal(typeName, desiredState, roleArn, region, accountId)));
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
        ObjectNode pe = response.putObject("ProgressEvent");
        pe.put("TypeName", event.typeName());
        pe.put("Identifier", event.identifier());
        pe.put("RequestToken", event.requestToken());
        pe.put("Operation", event.operation());
        pe.put("OperationStatus", event.operationStatus());
        if (event.errorCode() != null) {
            pe.put("ErrorCode", event.errorCode());
        }
        if (event.statusMessage() != null) {
            pe.put("StatusMessage", event.statusMessage());
        }
        if (event.resourceModel() != null) {
            pe.put("ResourceModel", event.resourceModel());
        }
        return Response.ok(response).build();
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

    /**
     * GetResourceRequestStatus declares only RequestTokenNotFoundException, so an absent token
     * reports that rather than the InvalidRequestException the other operations declare.
     */
    private String requestToken(JsonNode request) {
        String value = JsonNodes.asText(request.path("RequestToken"), null);
        if (value == null || value.isBlank()) {
            throw new AwsException("RequestTokenNotFoundException", "RequestToken is required.", 404);
        }
        return value;
    }

    private Response listResources(JsonNode request, String region, String accountId) {
        String typeName = required(request, "TypeName");
        assumableRole(request, accountId);
        ObjectNode response = mapper.createObjectNode();
        response.put("TypeName", typeName);
        ArrayNode resources = response.putArray("ResourceDescriptions");
        for (CloudControlService.ResourceDescription resource : service.listResources(region, accountId, typeName)) {
            ObjectNode node = mapper.createObjectNode();
            node.put("Identifier", resource.identifier());
            node.put("Properties", resource.properties());
            resources.add(node);
        }
        return Response.ok(response).build();
    }
}
