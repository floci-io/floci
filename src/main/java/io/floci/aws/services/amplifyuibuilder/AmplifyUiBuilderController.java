package io.floci.aws.services.amplifyuibuilder;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.amplifyuibuilder.AmplifyUiBuilderService.Kind;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.function.Supplier;

/**
 * Amplify UI Builder's REST JSON routes, mounted under {@link AmplifyUiBuilderRouteFilter#INTERNAL_PREFIX}. An answer
 * is the entity itself with an {@code ETag}, and a refusal names no error type.
 */
@Path(AmplifyUiBuilderRouteFilter.INTERNAL_PREFIX)
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class AmplifyUiBuilderController {

    private final AmplifyUiBuilderService service;
    private final AmplifyUiCodegenService codegen;
    private final AmplifyUiTokenService tokens;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public AmplifyUiBuilderController(AmplifyUiBuilderService service, AmplifyUiCodegenService codegen,
                                      AmplifyUiTokenService tokens, RegionResolver regionResolver,
                                      ObjectMapper objectMapper) {
        this.service = service;
        this.codegen = codegen;
        this.tokens = tokens;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/app/{appId}/environment/{environmentName}/components")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createComponent(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                    @PathParam("environmentName") String environment,
                                    String body) {
        return answer(() -> service.create(Kind.COMPONENT, appId, environment, readTree(body), region(headers)));
    }

    @GET
    @Path("/app/{appId}/environment/{environmentName}/components")
    public Response listComponents(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                   @PathParam("environmentName") String environment,
                                   @QueryParam("maxResults") String maxResults,
                                   @QueryParam("nextToken") String nextToken) {
        return answer(() -> service.list(Kind.COMPONENT, appId, environment, pageSize(maxResults), nextToken,
                region(headers)));
    }

    @GET
    @Path("/app/{appId}/environment/{environmentName}/components/{id}")
    public Response getComponent(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                 @PathParam("environmentName") String environment,
                                 @PathParam("id") String id) {
        return answer(() -> service.get(Kind.COMPONENT, appId, environment, id, region(headers)));
    }

    @PATCH
    @Path("/app/{appId}/environment/{environmentName}/components/{id}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateComponent(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                    @PathParam("environmentName") String environment,
                                    @PathParam("id") String id,
                                    String body) {
        return answer(() -> service.update(Kind.COMPONENT, appId, environment, id, readTree(body), region(headers)));
    }

    @DELETE
    @Path("/app/{appId}/environment/{environmentName}/components/{id}")
    public Response deleteComponent(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                    @PathParam("environmentName") String environment,
                                    @PathParam("id") String id) {
        return answer(() -> service.delete(Kind.COMPONENT, appId, environment, id, region(headers)));
    }

    @GET
    @Path("/export/app/{appId}/environment/{environmentName}/components")
    public Response exportComponents(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                     @PathParam("environmentName") String environment,
                                     @QueryParam("nextToken") String nextToken) {
        return answer(() -> service.export(Kind.COMPONENT, appId, environment, nextToken, region(headers)));
    }

    @POST
    @Path("/app/{appId}/environment/{environmentName}/forms")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createForm(@Context HttpHeaders headers, @PathParam("appId") String appId,
                               @PathParam("environmentName") String environment,
                               String body) {
        return answer(() -> service.create(Kind.FORM, appId, environment, readTree(body), region(headers)));
    }

    @GET
    @Path("/app/{appId}/environment/{environmentName}/forms")
    public Response listForms(@Context HttpHeaders headers, @PathParam("appId") String appId,
                              @PathParam("environmentName") String environment,
                              @QueryParam("maxResults") String maxResults,
                              @QueryParam("nextToken") String nextToken) {
        return answer(() -> service.list(Kind.FORM, appId, environment, pageSize(maxResults), nextToken,
                region(headers)));
    }

    @GET
    @Path("/app/{appId}/environment/{environmentName}/forms/{id}")
    public Response getForm(@Context HttpHeaders headers, @PathParam("appId") String appId,
                            @PathParam("environmentName") String environment,
                            @PathParam("id") String id) {
        return answer(() -> service.get(Kind.FORM, appId, environment, id, region(headers)));
    }

    @PATCH
    @Path("/app/{appId}/environment/{environmentName}/forms/{id}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateForm(@Context HttpHeaders headers, @PathParam("appId") String appId,
                               @PathParam("environmentName") String environment,
                               @PathParam("id") String id,
                               String body) {
        return answer(() -> service.update(Kind.FORM, appId, environment, id, readTree(body), region(headers)));
    }

    @DELETE
    @Path("/app/{appId}/environment/{environmentName}/forms/{id}")
    public Response deleteForm(@Context HttpHeaders headers, @PathParam("appId") String appId,
                               @PathParam("environmentName") String environment,
                               @PathParam("id") String id) {
        return answer(() -> service.delete(Kind.FORM, appId, environment, id, region(headers)));
    }

    @GET
    @Path("/export/app/{appId}/environment/{environmentName}/forms")
    public Response exportForms(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                @PathParam("environmentName") String environment,
                                @QueryParam("nextToken") String nextToken) {
        return answer(() -> service.export(Kind.FORM, appId, environment, nextToken, region(headers)));
    }

    @POST
    @Path("/app/{appId}/environment/{environmentName}/themes")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createTheme(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                @PathParam("environmentName") String environment,
                                String body) {
        return answer(() -> service.create(Kind.THEME, appId, environment, readTree(body), region(headers)));
    }

    @GET
    @Path("/app/{appId}/environment/{environmentName}/themes")
    public Response listThemes(@Context HttpHeaders headers, @PathParam("appId") String appId,
                               @PathParam("environmentName") String environment,
                               @QueryParam("maxResults") String maxResults,
                               @QueryParam("nextToken") String nextToken) {
        return answer(() -> service.list(Kind.THEME, appId, environment, pageSize(maxResults), nextToken,
                region(headers)));
    }

    @GET
    @Path("/app/{appId}/environment/{environmentName}/themes/{id}")
    public Response getTheme(@Context HttpHeaders headers, @PathParam("appId") String appId,
                             @PathParam("environmentName") String environment,
                             @PathParam("id") String id) {
        return answer(() -> service.get(Kind.THEME, appId, environment, id, region(headers)));
    }

    @PATCH
    @Path("/app/{appId}/environment/{environmentName}/themes/{id}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateTheme(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                @PathParam("environmentName") String environment,
                                @PathParam("id") String id,
                                String body) {
        return answer(() -> service.update(Kind.THEME, appId, environment, id, readTree(body), region(headers)));
    }

    @DELETE
    @Path("/app/{appId}/environment/{environmentName}/themes/{id}")
    public Response deleteTheme(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                @PathParam("environmentName") String environment,
                                @PathParam("id") String id) {
        return answer(() -> service.delete(Kind.THEME, appId, environment, id, region(headers)));
    }

    @GET
    @Path("/export/app/{appId}/environment/{environmentName}/themes")
    public Response exportThemes(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                 @PathParam("environmentName") String environment,
                                 @QueryParam("nextToken") String nextToken) {
        return answer(() -> service.export(Kind.THEME, appId, environment, nextToken, region(headers)));
    }

    @GET
    @Path("/app/{appId}/environment/{environmentName}/metadata")
    public Response getMetadata(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                @PathParam("environmentName") String environment) {
        return answer(() -> service.metadata(appId, environment, region(headers)));
    }

    @PUT
    @Path("/app/{appId}/environment/{environmentName}/metadata/features/{featureName}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response putMetadataFlag(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                    @PathParam("environmentName") String environment,
                                    @PathParam("featureName") String feature, String body) {
        return refusable(() -> {
            service.putFlag(appId, environment, feature, readTree(body), region(headers));
            return Response.noContent().build();
        });
    }

    @POST
    @Path("/app/{appId}/environment/{environmentName}/codegen-jobs")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response startCodegenJob(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                    @PathParam("environmentName") String environment,
                                    String body) {
        return answer(() -> codegen.start(appId, environment, readTree(body), region(headers)));
    }

    @GET
    @Path("/app/{appId}/environment/{environmentName}/codegen-jobs")
    public Response listCodegenJobs(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                    @PathParam("environmentName") String environment,
                                    @QueryParam("maxResults") String maxResults,
                                    @QueryParam("nextToken") String nextToken) {
        return answer(() -> codegen.list(appId, environment, pageSize(maxResults), nextToken, region(headers)));
    }

    @GET
    @Path("/app/{appId}/environment/{environmentName}/codegen-jobs/{id}")
    public Response getCodegenJob(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                  @PathParam("environmentName") String environment,
                                  @PathParam("id") String id) {
        return answer(() -> codegen.get(appId, environment, id, region(headers)));
    }

    @POST
    @Path("/tokens/{provider}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response exchangeCodeForToken(@Context HttpHeaders headers, @PathParam("provider") String provider,
                                         String body) {
        return answer(() -> tokens.exchange(provider, readTree(body), region(headers)));
    }

    @POST
    @Path("/tokens/{provider}/refresh")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response refreshToken(@Context HttpHeaders headers, @PathParam("provider") String provider, String body) {
        return answer(() -> tokens.refresh(provider, readTree(body), region(headers)));
    }

    private Response answer(Supplier<ObjectNode> call) {
        return refusable(() -> {
            String body = call.get().toString();
            return Response.ok(body).tag(new EntityTag(Digests.sha256Hex(body))).build();
        });
    }

    /** What {@code call} answers, or its refusal as AWS writes it: a message or an {@code errors} document alone. */
    private Response refusable(Supplier<Response> call) {
        try {
            return call.get();
        } catch (AwsException e) {
            ObjectNode refusal = objectMapper.createObjectNode();
            if (e.getExtendedData() == null) {
                refusal.put("message", e.getMessage());
            } else {
                refusal.set(AmplifyUiBuilderRequestShapes.ERRORS,
                        objectMapper.valueToTree(e.getExtendedData().get(AmplifyUiBuilderRequestShapes.ERRORS)));
            }
            return Response.status(e.getHttpStatus()).entity(refusal.toString()).build();
        }
    }

    private String region(HttpHeaders headers) {
        return regionResolver.resolveRegion(headers);
    }

    private static Integer pageSize(String maxResults) {
        return Pagination.parseMaxResults(maxResults, AmplifyUiBuilderRequestShapes.INVALID);
    }

    private JsonNode readTree(String body) {
        try {
            return objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (JacksonException e) {
            throw AmplifyUiBuilderService.untyped(400, "The request body is not valid JSON.");
        }
    }
}
