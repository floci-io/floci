package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.MediaTypes;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;

/** The package operations of the legacy Elasticsearch Service API. */
@Path("/2015-01-01")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class ElasticsearchPackageController {

    private final OpenSearchPackageApi packages;

    @Inject
    public ElasticsearchPackageController(OpenSearchPackageApi packages) {
        this.packages = packages;
    }

    @POST
    @Path("/packages")
    public Response createPackage(@Context HttpHeaders headers, String body) {
        return packages.create(headers, body, true);
    }

    @POST
    @Path("/packages/update")
    public Response updatePackage(@Context HttpHeaders headers, String body) {
        return packages.update(headers, body, true);
    }

    @POST
    @Path("/packages/describe")
    public Response describePackages(@Context HttpHeaders headers, String body) {
        return packages.describe(headers, body, true);
    }

    @DELETE
    @Path("/packages/{packageId}")
    public Response deletePackage(@Context HttpHeaders headers, @PathParam("packageId") String id) {
        return packages.delete(headers, id, true);
    }

    @GET
    @Path("/packages/{packageId}/history")
    public Response getPackageVersionHistory(@Context HttpHeaders headers, @PathParam("packageId") String id,
                                             @QueryParam("maxResults") String maxResults,
                                             @QueryParam("nextToken") String nextToken) {
        return packages.history(headers, id, maxResults, nextToken, true);
    }

    @GET
    @Path("/packages/{packageId}/domains")
    public Response listDomainsForPackage(@Context HttpHeaders headers, @PathParam("packageId") String id,
                                          @QueryParam("maxResults") String maxResults,
                                          @QueryParam("nextToken") String nextToken) {
        return packages.domainsOf(headers, id, maxResults, nextToken, true);
    }

    @GET
    @Path("/domain/{domainName}/packages")
    public Response listPackagesForDomain(@Context HttpHeaders headers, @PathParam("domainName") String domain,
                                          @QueryParam("maxResults") String maxResults,
                                          @QueryParam("nextToken") String nextToken) {
        return packages.packagesOf(headers, domain, maxResults, nextToken, true);
    }

    @POST
    @Path("/packages/associate/{packageId}/{domainName}")
    public Response associatePackage(@Context HttpHeaders headers, @PathParam("packageId") String id,
                                     @PathParam("domainName") String domain, String body) {
        return packages.associate(headers, id, domain, body, true);
    }

    @POST
    @Path("/packages/dissociate/{packageId}/{domainName}")
    public Response dissociatePackage(@Context HttpHeaders headers, @PathParam("packageId") String id,
                                      @PathParam("domainName") String domain) {
        return packages.dissociate(headers, id, domain, true);
    }
}
