package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.marketplace.MarketplaceDeploymentService.DeliveryOption;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class MarketplaceDeploymentController {
    private final MarketplaceDeploymentService service;
    private final ObjectReader strictReader;
    private final RequestContext requestContext;

    @Inject
    public MarketplaceDeploymentController(MarketplaceDeploymentService service, ObjectMapper mapper,
                                           RequestContext requestContext) {
        this.service = service;
        this.strictReader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.requestContext = requestContext;
    }

    @POST
    @Path("/catalogs/{catalog}/products/{productId}/deployment-parameters")
    public Response putDeploymentParameter(@PathParam("catalog") String catalog,
                                           @PathParam("productId") String productId,
                                           String body) {
        return Response.ok(service.putDeploymentParameter(
                catalog, productId, parse(body), region(), accountId())).build();
    }

    @POST
    @Path("/catalogs/{catalog}/products/{productId}/delivery-options/{deliveryOptionType}/deployment-configuration/jobs")
    public Response startDeploymentConfigurationJob(@PathParam("catalog") String catalog,
                                                    @PathParam("productId") String productId,
                                                    @PathParam("deliveryOptionType") String deliveryOptionType,
                                                    String body) {
        return Response.ok(service.startConfigurationJob(
                new DeliveryOption(catalog, productId, deliveryOptionType), parse(body), region(), accountId())).build();
    }

    @GET
    @Path("/catalogs/{catalog}/products/{productId}/delivery-options/{deliveryOptionType}/deployment-configuration/jobs")
    public Response listDeploymentConfigurationJobs(@PathParam("catalog") String catalog,
                                                    @PathParam("productId") String productId,
                                                    @PathParam("deliveryOptionType") String deliveryOptionType,
                                                    @QueryParam("maxResults") String maxResults,
                                                    @Context UriInfo uriInfo) {
        return Response.ok(service.listConfigurationJobs(
                new DeliveryOption(catalog, productId, deliveryOptionType), maxResults,
                Pagination.rawQueryToken(uriInfo, "nextToken"), region(), accountId())).build();
    }

    @GET
    @Path("/catalogs/{catalog}/products/{productId}/delivery-options/{deliveryOptionType}/deployment-configuration/jobs/{jobId}")
    public Response getDeploymentConfigurationJob(@PathParam("catalog") String catalog,
                                                  @PathParam("productId") String productId,
                                                  @PathParam("deliveryOptionType") String deliveryOptionType,
                                                  @PathParam("jobId") String jobId) {
        return Response.ok(service.getConfigurationJob(
                new DeliveryOption(catalog, productId, deliveryOptionType), jobId, region())).build();
    }

    @GET
    @Path("/catalogs/{catalog}/products/{productId}/delivery-options/{deliveryOptionType}/deployment-configuration")
    public Response getDeploymentConfiguration(@PathParam("catalog") String catalog,
                                               @PathParam("productId") String productId,
                                               @PathParam("deliveryOptionType") String deliveryOptionType) {
        return Response.ok(service.getConfiguration(
                new DeliveryOption(catalog, productId, deliveryOptionType), region())).build();
    }

    private JsonNode parse(String body) {
        try {
            JsonNode request = strictReader.readTree(body == null || body.isBlank() ? "{}" : body);
            if (request == null || !request.isObject()) {
                throw validation("Request body must be a JSON object.");
            }
            return request;
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw validation("Request body is not valid JSON.");
        }
    }

    private String region() {
        return requestContext.getRegion() == null ? "us-east-1" : requestContext.getRegion(); // partition-literal: fallback to Marketplace's own region when the request carries none
    }

    private String accountId() {
        return requestContext.getAccountId() == null ? "000000000000" : requestContext.getAccountId();
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
