package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RequestContext;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

@Path("/")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class MarketplaceReportingController {
    private final MarketplaceReportingService service;
    private final ObjectReader strictReader;
    private final RequestContext context;

    @Inject
    public MarketplaceReportingController(MarketplaceReportingService service, ObjectMapper mapper, RequestContext context) {
        this.service = service;
        this.strictReader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.context = context;
    }

    @POST
    @Path("/getBuyerDashboard")
    public Response getBuyerDashboard(String body) {
        return Response.ok(service.getBuyerDashboard(parse(body), accountId())).build();
    }

    private JsonNode parse(String body) {
        try {
            JsonNode node = strictReader.readTree(body == null || body.isBlank() ? "{}" : body);
            if (node == null || !node.isObject()) {
                throw badRequest("Request body must be a JSON object.");
            }
            return node;
        } catch (AwsException e) { throw e; }
        catch (Exception e) { throw badRequest("Request body is not valid JSON."); }
    }

    private String accountId() { return context.getAccountId() == null ? "000000000000" : context.getAccountId(); }
    private static AwsException badRequest(String message) { return new AwsException("BadRequestException", message, 400); }
}
