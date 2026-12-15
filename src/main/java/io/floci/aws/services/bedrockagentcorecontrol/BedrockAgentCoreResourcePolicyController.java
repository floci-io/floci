package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Path("/resourcepolicy")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class BedrockAgentCoreResourcePolicyController {

    private static final Logger LOG = Logger.getLogger(BedrockAgentCoreResourcePolicyController.class);

    private final BedrockAgentCoreResourcePolicyService service;
    private final ObjectMapper objectMapper;

    @Inject
    public BedrockAgentCoreResourcePolicyController(BedrockAgentCoreResourcePolicyService service,
                                                    ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
    }

    @GET
    @Path("/{resourceArn:.+}")
    public Response getResourcePolicy(@PathParam("resourceArn") String resourceArn) {
        try {
            ObjectNode out = objectMapper.createObjectNode();
            out.put("policy", service.get(resourceArn));
            return Response.ok(out).build();
        } catch (Exception e) {
            return error(e, "getting resource policy");
        }
    }

    @PUT
    @Path("/{resourceArn:.+}")
    public Response putResourcePolicy(@PathParam("resourceArn") String resourceArn, String body) {
        try {
            JsonNode request = objectMapper.readTree(body != null && !body.isBlank() ? body : "{}");
            if (!request.isObject() || !request.hasNonNull("policy")) {
                throw new AwsException("ValidationException", "policy is required", 400);
            }
            ObjectNode out = objectMapper.createObjectNode();
            out.put("policy", service.put(resourceArn, JsonNodes.asText(request.get("policy"))));
            return Response.status(201).entity(out).build();
        } catch (Exception e) {
            return error(e, "putting resource policy");
        }
    }

    @DELETE
    @Path("/{resourceArn:.+}")
    public Response deleteResourcePolicy(@PathParam("resourceArn") String resourceArn) {
        try {
            service.delete(resourceArn);
            return Response.noContent().build();
        } catch (Exception e) {
            return error(e, "deleting resource policy");
        }
    }

    private Response error(Exception e, String action) {
        return BedrockAgentCoreControllerSupport.error(LOG, e, action);
    }
}
