package io.floci.aws.services.iot;

import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.IamOperation;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iot.model.IotPackage;
import io.floci.aws.services.iot.model.IotPackageConfiguration;
import io.floci.aws.services.iot.model.IotPackageVersion;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * REST-JSON routes for the AWS IoT software package catalog, on the paths the AWS SDKs use.
 * {@link IotPackageRouteFilter} moves requests signed for IoT under this controller's internal prefix.
 * IoT has no vendored REST routes, so each method names the IAM operation it is checked as.
 */
@Path(IotPackageRouteFilter.INTERNAL_PREFIX)
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class IotPackageController {

    private final IotPackageService packageService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public IotPackageController(IotPackageService packageService, RegionResolver regionResolver,
                                ObjectMapper objectMapper) {
        this.packageService = packageService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @PUT
    @Path("/packages/{packageName}")
    @IamOperation(namespace = "iot", operation = "CreatePackage")
    public Response createPackage(@Context HttpHeaders headers, @PathParam("packageName") String packageName,
                                  String body) {
        IotPackage created = packageService.createPackage(packageName, IotRequestBody.read(objectMapper, body),
                regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode()
                .put("packageName", created.packageName())
                .put("packageArn", created.packageArn());
        putIfPresent(response, "description", created.description());
        return Response.ok(response).build();
    }

    @GET
    @Path("/packages/{packageName}")
    @IamOperation(namespace = "iot", operation = "GetPackage")
    public Response getPackage(@Context HttpHeaders headers, @PathParam("packageName") String packageName) {
        IotPackage found = packageService.getPackage(packageName, regionResolver.resolveRegion(headers));
        ObjectNode response = summary(found).put("packageArn", found.packageArn());
        putIfPresent(response, "description", found.description());
        return Response.ok(response).build();
    }

    @GET
    @Path("/packages")
    @IamOperation(namespace = "iot", operation = "ListPackages")
    public Response listPackages(@Context HttpHeaders headers, @QueryParam("maxResults") String maxResults,
                                 @QueryParam("nextToken") String nextToken) {
        PaginatedResult<IotPackage> page = packageService.listPackages(pageSize(maxResults), nextToken,
                regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaries = response.putArray("packageSummaries");
        page.items().forEach(item -> summaries.add(summary(item)));
        putIfPresent(response, "nextToken", page.nextToken());
        return Response.ok(response).build();
    }

    @PATCH
    @Path("/packages/{packageName}")
    @IamOperation(namespace = "iot", operation = "UpdatePackage")
    public Response updatePackage(@Context HttpHeaders headers, @PathParam("packageName") String packageName,
                                  String body) {
        packageService.updatePackage(packageName, IotRequestBody.read(objectMapper, body),
                regionResolver.resolveRegion(headers));
        return empty();
    }

    @DELETE
    @Path("/packages/{packageName}")
    @Consumes(MediaType.WILDCARD)
    @IamOperation(namespace = "iot", operation = "DeletePackage")
    public Response deletePackage(@Context HttpHeaders headers, @PathParam("packageName") String packageName) {
        packageService.deletePackage(packageName, regionResolver.resolveRegion(headers));
        return empty();
    }

    @PUT
    @Path("/packages/{packageName}/versions/{versionName}")
    @IamOperation(namespace = "iot", operation = "CreatePackageVersion")
    public Response createPackageVersion(@Context HttpHeaders headers, @PathParam("packageName") String packageName,
                                         @PathParam("versionName") String versionName, String body) {
        IotPackageVersion created = packageService.createPackageVersion(packageName, versionName,
                IotRequestBody.read(objectMapper, body), regionResolver.resolveRegion(headers));
        return Response.ok(version(created)).build();
    }

    @GET
    @Path("/packages/{packageName}/versions/{versionName}")
    @IamOperation(namespace = "iot", operation = "GetPackageVersion")
    public Response getPackageVersion(@Context HttpHeaders headers, @PathParam("packageName") String packageName,
                                      @PathParam("versionName") String versionName) {
        IotPackageVersion found = packageService.getPackageVersion(packageName, versionName,
                regionResolver.resolveRegion(headers));
        ObjectNode response = version(found)
                .put("creationDate", EpochSeconds.fromInstant(found.creationDate()))
                .put("lastModifiedDate", EpochSeconds.fromInstant(found.lastModifiedDate()));
        if (found.artifact() != null) {
            ObjectNode location = response.putObject("artifact").putObject("s3Location");
            putIfPresent(location, "bucket", found.artifact().bucket());
            putIfPresent(location, "key", found.artifact().key());
            putIfPresent(location, "version", found.artifact().version());
        }
        putIfPresent(response, "recipe", found.recipe());
        return Response.ok(response).build();
    }

    @GET
    @Path("/packages/{packageName}/versions")
    @IamOperation(namespace = "iot", operation = "ListPackageVersions")
    public Response listPackageVersions(@Context HttpHeaders headers, @PathParam("packageName") String packageName,
                                        @QueryParam("status") String status,
                                        @QueryParam("maxResults") String maxResults,
                                        @QueryParam("nextToken") String nextToken) {
        PaginatedResult<IotPackageVersion> page = packageService.listPackageVersions(packageName, status,
                pageSize(maxResults), nextToken, regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaries = response.putArray("packageVersionSummaries");
        page.items().forEach(item -> summaries.addObject()
                .put("packageName", item.packageName())
                .put("versionName", item.versionName())
                .put("status", item.status())
                .put("creationDate", EpochSeconds.fromInstant(item.creationDate()))
                .put("lastModifiedDate", EpochSeconds.fromInstant(item.lastModifiedDate())));
        putIfPresent(response, "nextToken", page.nextToken());
        return Response.ok(response).build();
    }

    @PATCH
    @Path("/packages/{packageName}/versions/{versionName}")
    @IamOperation(namespace = "iot", operation = "UpdatePackageVersion")
    public Response updatePackageVersion(@Context HttpHeaders headers, @PathParam("packageName") String packageName,
                                         @PathParam("versionName") String versionName, String body) {
        packageService.updatePackageVersion(packageName, versionName, IotRequestBody.read(objectMapper, body),
                regionResolver.resolveRegion(headers));
        return empty();
    }

    @DELETE
    @Path("/packages/{packageName}/versions/{versionName}")
    @Consumes(MediaType.WILDCARD)
    @IamOperation(namespace = "iot", operation = "DeletePackageVersion")
    public Response deletePackageVersion(@Context HttpHeaders headers, @PathParam("packageName") String packageName,
                                         @PathParam("versionName") String versionName) {
        packageService.deletePackageVersion(packageName, versionName, regionResolver.resolveRegion(headers));
        return empty();
    }

    @GET
    @Path("/package-configuration")
    @IamOperation(namespace = "iot", operation = "GetPackageConfiguration")
    public Response getPackageConfiguration(@Context HttpHeaders headers) {
        IotPackageConfiguration configuration = packageService.getPackageConfiguration(
                regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode jobs = response.putObject("versionUpdateByJobsConfig").put("enabled", configuration.enabled());
        putIfPresent(jobs, "roleArn", configuration.roleArn());
        return Response.ok(response).build();
    }

    @PATCH
    @Path("/package-configuration")
    @IamOperation(namespace = "iot", operation = "UpdatePackageConfiguration")
    public Response updatePackageConfiguration(@Context HttpHeaders headers, String body) {
        packageService.updatePackageConfiguration(IotRequestBody.read(objectMapper, body),
                regionResolver.resolveRegion(headers));
        return empty();
    }

    private static Integer pageSize(String maxResults) {
        return Pagination.parseMaxResults(maxResults, "ValidationException");
    }

    private ObjectNode summary(IotPackage item) {
        ObjectNode node = objectMapper.createObjectNode().put("packageName", item.packageName());
        putIfPresent(node, "defaultVersionName", item.defaultVersionName());
        return node.put("creationDate", EpochSeconds.fromInstant(item.creationDate()))
                .put("lastModifiedDate", EpochSeconds.fromInstant(item.lastModifiedDate()));
    }

    /** The members CreatePackageVersion and GetPackageVersion share. */
    private ObjectNode version(IotPackageVersion item) {
        ObjectNode node = objectMapper.createObjectNode()
                .put("packageVersionArn", item.packageVersionArn())
                .put("packageName", item.packageName())
                .put("versionName", item.versionName())
                .put("status", item.status());
        putIfPresent(node, "description", item.description());
        ObjectNode attributes = node.putObject("attributes");
        item.attributes().forEach(attributes::put);
        return node;
    }

    private Response empty() {
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private static void putIfPresent(ObjectNode node, String member, String value) {
        if (value != null) {
            node.put(member, value);
        }
    }
}
