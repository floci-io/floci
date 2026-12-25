package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.TaggingApiOnly;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

/**
 * Lambda tag endpoints — use the /2017-03-31 API version prefix.
 *
 * TagResource:   POST   /2017-03-31/tags/{ARN}
 * ListTags:      GET    /2017-03-31/tags/{ARN}
 * UntagResource: DELETE /2017-03-31/tags/{ARN}?tagKeys=...
 *
 * MicroVM-family ARNs share this route with classic Lambda resources; {@link LambdaTagHandler}
 * dispatches between them. A function's ARN is acted on in the account it names
 * ({@link LambdaService#inTaggedFunctionsAccount}).
 */
@Path("/2017-03-31")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class LambdaTagController {

    private final LambdaTagHandler tagHandler;
    private final LambdaService lambdaService;
    private final ObjectMapper objectMapper;

    @Inject
    public LambdaTagController(@TaggingApiOnly LambdaTagHandler tagHandler, LambdaService lambdaService,
                               ObjectMapper objectMapper) {
        this.tagHandler = tagHandler;
        this.lambdaService = lambdaService;
        this.objectMapper = objectMapper;
    }

    @GET
    @Path("/tags/{arn}")
    public Response listTags(@PathParam("arn") String arn) {
        ObjectNode root = objectMapper.createObjectNode();
        ObjectNode tagsNode = root.putObject("Tags");
        lambdaService.inTaggedFunctionsAccount(arn, () -> tagHandler.listTags(null, arn)).forEach(tagsNode::put);
        return Response.ok(root).build();
    }

    @POST
    @Path("/tags/{arn}")
    public Response tagResource(@PathParam("arn") String arn, String body) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            Map<String, String> tags = LambdaService.requestTags(request);
            if (tags == null) {
                throw new AwsException("InvalidParameterValueException", "Tags is required", 400);
            }
            lambdaService.inTaggedFunctionsAccount(arn, () -> {
                tagHandler.tagResource(null, arn, tags);
                return null;
            });
            return Response.noContent().build();
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InvalidParameterValueException", e.getMessage(), 400);
        }
    }

    @DELETE
    @Path("/tags/{arn}")
    public Response untagResource(@PathParam("arn") String arn,
                                  @QueryParam("tagKeys") List<String> tagKeys) {
        lambdaService.inTaggedFunctionsAccount(arn, () -> {
            tagHandler.untagResource(null, arn, tagKeys);
            return null;
        });
        return Response.noContent().build();
    }
}
