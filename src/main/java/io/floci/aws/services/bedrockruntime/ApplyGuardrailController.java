package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import io.smallrye.common.annotation.Blocking;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

/** {@code ApplyGuardrail}: {@code POST /guardrail/{guardrailIdentifier}/version/{guardrailVersion}/apply}. */
@Path("/guardrail")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class ApplyGuardrailController {

    private final ApplyGuardrailService service;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final ObjectReader strictBodyReader;

    @Inject
    public ApplyGuardrailController(ApplyGuardrailService service, RegionResolver regionResolver,
            ObjectMapper objectMapper) {
        this.service = service;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.strictBodyReader = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @POST
    @Blocking
    @Path("/{guardrailIdentifier:.+}/version/{guardrailVersion}/apply")
    public Response applyGuardrail(@PathParam("guardrailIdentifier") String guardrailIdentifier,
            @PathParam("guardrailVersion") String guardrailVersion, @Context HttpHeaders headers, String body) {
        JsonNode request;
        try {
            request = body == null || body.isBlank() ? objectMapper.createObjectNode() : strictBodyReader.readTree(body);
        } catch (JacksonException e) {
            throw new AwsException("ValidationException", "Malformed request body: " + e.getOriginalMessage(), 400);
        }
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(service.apply(region, guardrailIdentifier, guardrailVersion, request)).build();
    }
}
