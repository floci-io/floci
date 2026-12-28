package io.floci.aws.services.imagebuilder;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * EC2 Image Builder REST JSON controller, mounted under {@link ImageBuilderRouteFilter#INTERNAL_PREFIX}.
 */
@Path(ImageBuilderRouteFilter.INTERNAL_PREFIX)
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class ImageBuilderController {

    private final ImageBuilderService service;
    private final ImageBuilderComponentService components;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public ImageBuilderController(ImageBuilderService service,
                                  ImageBuilderComponentService components,
                                  RegionResolver regionResolver,
                                  ObjectMapper objectMapper) {
        this.service = service;
        this.components = components;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @PUT
    @Path("/CreateInfrastructureConfiguration")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createInfrastructureConfiguration(@Context HttpHeaders headers, String body) {
        return Response.ok(service.createInfrastructureConfiguration(readTree(body), region(headers)).toString())
                .build();
    }

    @GET
    @Path("/GetInfrastructureConfiguration")
    public Response getInfrastructureConfiguration(
            @Context HttpHeaders headers,
            @QueryParam("infrastructureConfigurationArn") String arn) {
        return Response.ok(service.getInfrastructureConfiguration(arn, region(headers)).toString()).build();
    }

    @POST
    @Path("/ListInfrastructureConfigurations")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response listInfrastructureConfigurations(@Context HttpHeaders headers, String body) {
        return Response.ok(service.listInfrastructureConfigurations(readTree(body), region(headers)).toString())
                .build();
    }

    @PUT
    @Path("/UpdateInfrastructureConfiguration")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateInfrastructureConfiguration(@Context HttpHeaders headers, String body) {
        return Response.ok(service.updateInfrastructureConfiguration(readTree(body), region(headers)).toString())
                .build();
    }

    @DELETE
    @Path("/DeleteInfrastructureConfiguration")
    public Response deleteInfrastructureConfiguration(
            @Context HttpHeaders headers,
            @QueryParam("infrastructureConfigurationArn") String arn) {
        return Response.ok(service.deleteInfrastructureConfiguration(arn, region(headers)).toString()).build();
    }

    @PUT
    @Path("/CreateComponent")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createComponent(@Context HttpHeaders headers, String body) {
        return Response.ok(components.createComponent(readTree(body), region(headers)).toString()).build();
    }

    @GET
    @Path("/GetComponent")
    public Response getComponent(@Context HttpHeaders headers, @QueryParam("componentBuildVersionArn") String arn) {
        return Response.ok(components.getComponent(arn, region(headers)).toString()).build();
    }

    @POST
    @Path("/ListComponents")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response listComponents(@Context HttpHeaders headers, String body) {
        return Response.ok(components.listComponents(readTree(body), region(headers)).toString()).build();
    }

    @POST
    @Path("/ListComponentBuildVersions")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response listComponentBuildVersions(@Context HttpHeaders headers, String body) {
        return Response.ok(components.listComponentBuildVersions(readTree(body), region(headers)).toString()).build();
    }

    @DELETE
    @Path("/DeleteComponent")
    public Response deleteComponent(@Context HttpHeaders headers, @QueryParam("componentBuildVersionArn") String arn) {
        return Response.ok(components.deleteComponent(arn, region(headers)).toString()).build();
    }

    @PUT
    @Path("/CreateImage")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createImage(@Context HttpHeaders headers, String body) {
        service.unsupportedBuildOperation("CreateImage");
        return Response.noContent().build();
    }

    @PUT
    @Path("/StartImagePipelineExecution")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response startImagePipelineExecution(@Context HttpHeaders headers, String body) {
        service.unsupportedBuildOperation("StartImagePipelineExecution");
        return Response.noContent().build();
    }

    private String region(HttpHeaders headers) {
        return regionResolver.resolveRegion(headers);
    }

    private JsonNode readTree(String body) {
        try {
            return objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (JacksonException e) {
            throw new AwsException("InvalidParameterException", "The request body is not valid JSON.", 400);
        }
    }
}
